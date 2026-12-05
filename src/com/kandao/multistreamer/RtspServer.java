package com.kandao.multistreamer;

import android.util.Base64;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Servidor RTSP (RFC 2326) + RTP H.264 (RFC 6184) liviano para exponer las cámaras
 * (especialmente cam2 y cam3 raw fisheye) a clientes ONVIF / VLC / Frigate / FFmpeg.
 *
 * URLs:
 *   rtsp://<ip>:8554/cam2
 *   rtsp://<ip>:8554/cam3
 *   rtsp://<ip>:8554/cam0
 */
public class RtspServer {

    public interface StreamProvider {
        Fmp4Muxer.SpsPps getSpsPps(String cameraId);
        int getWidth(String cameraId);
        int getHeight(String cameraId);
        int getFps();
        boolean hasCamera(String cameraId);
        void requestSyncFrame(String cameraId);
        long getNtpTimeUs();
        void log(String msg);
    }

    public static class RtspClient {
        final String cameraId;
        final String sessionId;
        final Socket socket;
        final OutputStream tcpOut;
        final boolean useTcpInterleaved;
        final int interleavedChannel;
        final InetAddress udpAddr;
        final int udpPort;
        final DatagramSocket udpSocket;

        final int ssrc = new Random().nextInt();
        int seqNum = new Random().nextInt(30000);
        long rtpTimestamp = 0;
        long rtpPacketCount = 0;
        long rtpOctetCount = 0;
        long lastRtcpSrMs = 0;
        long rtpBasePtsUs = -1;
        long rtpBaseRandom = (new Random().nextInt() & 0x7FFFFFFFL);
        volatile boolean playing = false;
        volatile boolean active = true;
        volatile boolean waitingForKeyframe = true;
        final ArrayBlockingQueue<FrameItem> queue = new ArrayBlockingQueue<>(3);

        static class FrameItem {
            final byte[] annexB;
            final boolean isKey;
            final long ptsUs;
            final long captureNtpUs;
            FrameItem(byte[] annexB, boolean isKey, long ptsUs, long captureNtpUs) {
                this.annexB = annexB;
                this.isKey = isKey;
                this.ptsUs = ptsUs;
                this.captureNtpUs = captureNtpUs;
            }
        }

        RtspClient(String cameraId, String sessionId, Socket socket, OutputStream tcpOut,
                   boolean useTcpInterleaved, int interleavedChannel,
                   InetAddress udpAddr, int udpPort, DatagramSocket udpSocket) {
            this.cameraId = cameraId;
            this.sessionId = sessionId;
            this.socket = socket;
            this.tcpOut = tcpOut;
            this.useTcpInterleaved = useTcpInterleaved;
            this.interleavedChannel = interleavedChannel;
            this.udpAddr = udpAddr;
            this.udpPort = udpPort;
            this.udpSocket = udpSocket;
        }

        boolean offer(byte[] annexB, boolean isKey, long ptsUs, long captureNtpUs) {
            if (!active || !playing) return false;
            if (waitingForKeyframe) {
                if (!isKey) return false;
                waitingForKeyframe = false;
            }
            FrameItem item = new FrameItem(annexB, isKey, ptsUs, captureNtpUs);
            if (!queue.offer(item)) {
                // Cola llena: vaciar frames viejos para mantener latencia mínima
                queue.clear();
                if (isKey) {
                    queue.offer(item);
                    return false;
                } else {
                    waitingForKeyframe = true;
                    return true; // indicar al servidor que pida sync frame
                }
            }
            return false;
        }

        void close() {
            active = false;
            playing = false;
            if (udpSocket != null) {
                try { udpSocket.close(); } catch (Exception ignored) {}
            }
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private final int mPort;
    private final StreamProvider mProvider;
    private volatile boolean mRunning = false;
    private ServerSocket mServerSocket;
    private final List<RtspClient> mClients = new CopyOnWriteArrayList<>();

    public RtspServer(int port, StreamProvider provider) {
        this.mPort = port;
        this.mProvider = provider;
    }

    public int getPort() {
        return mPort;
    }

    public int getClientCount(String cameraId) {
        int count = 0;
        for (RtspClient c : mClients) {
            if (c.active && c.cameraId.equals(cameraId)) count++;
        }
        return count;
    }

    public void start() {
        if (mRunning) return;
        mRunning = true;
        new Thread(this::acceptLoop, "RtspServerAccept").start();
    }

    public void stop() {
        mRunning = false;
        for (RtspClient c : mClients) {
            c.close();
        }
        mClients.clear();
        if (mServerSocket != null) {
            try { mServerSocket.close(); } catch (Exception ignored) {}
            mServerSocket = null;
        }
    }

    /**
     * Llamado por MultiStreamService cada vez que MediaCodec entrega un frame H.264 Annex-B.
     */
    public void onH264Frame(String cameraId, byte[] annexB, boolean isKeyFrame, long presentationTimeUs) {
        if (!mRunning || mClients.isEmpty()) return;
        long ntpUs = mProvider.getNtpTimeUs();
        boolean needSync = false;
        for (RtspClient client : mClients) {
            if (client.active && client.playing && client.cameraId.equals(cameraId)) {
                if (client.offer(annexB, isKeyFrame, presentationTimeUs, ntpUs)) {
                    needSync = true;
                }
            }
        }
        if (needSync) {
            mProvider.requestSyncFrame(cameraId);
        }
    }

    private void acceptLoop() {
        try {
            mServerSocket = new ServerSocket(mPort);
            mServerSocket.setReuseAddress(true);
            mProvider.log("[+] Servidor RTSP activo en rtsp://" + MultiStreamService.getLocalIpAddress()
                    + ":" + mPort + "/cam2 y /cam3");
            while (mRunning && !mServerSocket.isClosed()) {
                Socket socket = mServerSocket.accept();
                new Thread(() -> handleConnection(socket), "RtspConn").start();
            }
        } catch (Exception e) {
            if (mRunning) {
                mProvider.log("[-] Error RTSP server puerto " + mPort + ": " + e.getMessage());
            }
        }
    }

    private void handleConnection(Socket socket) {
        RtspClient activeClient = null;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(30000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = socket.getOutputStream();

            String sessionId = String.format(Locale.US, "%08X", new Random().nextInt());
            String selectedCam = "2";
            boolean useTcp = true;
            int interleavedCh = 0;
            int clientUdpPort = 50000;
            DatagramSocket udpSock = null;

            while (mRunning && !socket.isClosed()) {
                String reqLine = reader.readLine();
                if (reqLine == null) break;
                reqLine = reqLine.trim();
                if (reqLine.isEmpty()) continue;

                String[] parts = reqLine.split(" ");
                String method = parts.length > 0 ? parts[0].toUpperCase(Locale.US) : "";
                String uri = parts.length > 1 ? parts[1] : "";

                String cseq = "1";
                String transport = "";
                String line;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                        String v = line.substring(colon + 1).trim();
                        if ("cseq".equals(k)) cseq = v;
                        else if ("transport".equals(k)) transport = v;
                    }
                }

                String parsedCam = extractCameraIdFromUri(uri);
                if (parsedCam != null) selectedCam = parsedCam;

                if ("OPTIONS".equals(method)) {
                    writeRtsp(out, "RTSP/1.0 200 OK\r\n" +
                            "CSeq: " + cseq + "\r\n" +
                            "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER\r\n\r\n");
                } else if ("DESCRIBE".equals(method)) {
                    if (!mProvider.hasCamera(selectedCam)) {
                        writeRtsp(out, "RTSP/1.0 404 Not Found\r\nCSeq: " + cseq + "\r\n\r\n");
                        continue;
                    }
                    String sdp = buildSdp(selectedCam);
                    byte[] sdpBytes = sdp.getBytes(StandardCharsets.UTF_8);
                    writeRtsp(out, "RTSP/1.0 200 OK\r\n" +
                            "CSeq: " + cseq + "\r\n" +
                            "Content-Base: " + uri + (uri.endsWith("/") ? "" : "/") + "\r\n" +
                            "Content-Type: application/sdp\r\n" +
                            "Content-Length: " + sdpBytes.length + "\r\n\r\n" + sdp);
                } else if ("SETUP".equals(method)) {
                    if (transport.toUpperCase(Locale.US).contains("TCP")) {
                        useTcp = true;
                        interleavedCh = parseInterleaved(transport);
                        writeRtsp(out, "RTSP/1.0 200 OK\r\n" +
                                "CSeq: " + cseq + "\r\n" +
                                "Transport: RTP/AVP/TCP;unicast;interleaved=" + interleavedCh + "-" + (interleavedCh + 1) + "\r\n" +
                                "Session: " + sessionId + ";timeout=60\r\n\r\n");
                    } else {
                        useTcp = false;
                        clientUdpPort = parseClientPort(transport);
                        if (udpSock == null) udpSock = new DatagramSocket();
                        int serverPort = udpSock.getLocalPort();
                        writeRtsp(out, "RTSP/1.0 200 OK\r\n" +
                                "CSeq: " + cseq + "\r\n" +
                                "Transport: RTP/AVP;unicast;client_port=" + clientUdpPort + "-" + (clientUdpPort + 1) +
                                ";server_port=" + serverPort + "-" + (serverPort + 1) + "\r\n" +
                                "Session: " + sessionId + ";timeout=60\r\n\r\n");
                    }
                } else if ("PLAY".equals(method)) {
                    writeRtsp(out, "RTSP/1.0 200 OK\r\n" +
                            "CSeq: " + cseq + "\r\n" +
                            "Session: " + sessionId + "\r\n" +
                            "Range: npt=0.000-\r\n\r\n");

                    if (activeClient == null) {
                        activeClient = new RtspClient(selectedCam, sessionId, socket, out,
                                useTcp, interleavedCh, socket.getInetAddress(), clientUdpPort, udpSock);
                        activeClient.playing = true;
                        mClients.add(activeClient);
                        mProvider.log("[+] Cliente RTSP conectado a /cam" + selectedCam + " (" +
                                (useTcp ? "TCP" : "UDP") + ") desde " + socket.getRemoteSocketAddress());
                        mProvider.requestSyncFrame(selectedCam);
                        final RtspClient clientRef = activeClient;
                        new Thread(() -> sendRtpLoop(clientRef), "RtspSender-" + selectedCam).start();
                    }
                } else if ("GET_PARAMETER".equals(method)) {
                    writeRtsp(out, "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nSession: " + sessionId + "\r\n\r\n");
                } else if ("TEARDOWN".equals(method)) {
                    writeRtsp(out, "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nSession: " + sessionId + "\r\n\r\n");
                    break;
                } else {
                    writeRtsp(out, "RTSP/1.0 501 Not Implemented\r\nCSeq: " + cseq + "\r\n\r\n");
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (activeClient != null) {
                activeClient.close();
                mClients.remove(activeClient);
                mProvider.log("[*] Cliente RTSP desconectado de /cam" + activeClient.cameraId);
            }
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void sendRtpLoop(RtspClient client) {
        ByteArrayOutputStream tcpBatch = client.useTcpInterleaved ? new ByteArrayOutputStream(65536) : null;
        try {
            while (mRunning && client.active && client.playing) {
                RtspClient.FrameItem item = client.queue.poll(2, TimeUnit.SECONDS);
                if (item == null) continue;

                long ptsUs = item.ptsUs > 0 ? item.ptsUs : (System.nanoTime() / 1000L);
                if (client.rtpBasePtsUs < 0) {
                    client.rtpBasePtsUs = ptsUs;
                }
                long relUs = Math.max(0L, ptsUs - client.rtpBasePtsUs);
                client.rtpTimestamp = (client.rtpBaseRandom + ((relUs * 90L) / 1000L)) & 0xFFFFFFFFL;

                // Emitir RTCP Sender Report (RFC 3550) con timestamp NTP de 64 bits al iniciar y cada 1.5s
                long nowMs = System.currentTimeMillis();
                if (client.lastRtcpSrMs == 0 || (nowMs - client.lastRtcpSrMs) >= 1500) {
                    sendRtcpSenderReport(client, item.captureNtpUs, client.rtpTimestamp);
                    client.lastRtcpSrMs = nowMs;
                }

                if (tcpBatch != null) tcpBatch.reset();
                List<byte[]> nalus = Fmp4Muxer.splitAnnexBNalus(item.annexB);
                for (int i = 0; i < nalus.size(); i++) {
                    byte[] nalu = nalus.get(i);
                    if (nalu.length == 0) continue;
                    boolean lastNalu = (i == nalus.size() - 1);
                    sendNaluRtp(client, nalu, client.rtpTimestamp, lastNalu, tcpBatch);
                }
                if (tcpBatch != null && tcpBatch.size() > 0) {
                    synchronized (client.tcpOut) {
                        tcpBatch.writeTo(client.tcpOut);
                        client.tcpOut.flush();
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            client.close();
            mClients.remove(client);
        }
    }

    /**
     * Construye y envía un paquete RTCP Sender Report (PT=200, 28 bytes) asociando el
     * reloj NTP de 64 bits con el timestamp RTP de 90 kHz para sincronización multi-cámara.
     */
    private void sendRtcpSenderReport(RtspClient client, long unixUs, long rtpTs) throws IOException {
        long ntp64 = NtpClockSync.unixUsToNtp64(unixUs);
        byte[] sr = new byte[28];
        sr[0] = (byte) 0x80; // V=2, P=0, RC=0
        sr[1] = (byte) 200;  // PT=200 (SR)
        sr[2] = 0x00;
        sr[3] = 0x06;        // length = 6 (7 32-bit words - 1 = 28 bytes)
        writeIntBE(sr, 4, client.ssrc);
        writeIntBE(sr, 8, (int) ((ntp64 >>> 32) & 0xFFFFFFFFL));
        writeIntBE(sr, 12, (int) (ntp64 & 0xFFFFFFFFL));
        writeIntBE(sr, 16, (int) (rtpTs & 0xFFFFFFFFL));
        writeIntBE(sr, 20, (int) (client.rtpPacketCount & 0xFFFFFFFFL));
        writeIntBE(sr, 24, (int) (client.rtpOctetCount & 0xFFFFFFFFL));

        if (client.useTcpInterleaved) {
            byte[] frame = new byte[4 + sr.length];
            frame[0] = '$';
            frame[1] = (byte) ((client.interleavedChannel + 1) & 0xFF);
            frame[2] = (byte) ((sr.length >> 8) & 0xFF);
            frame[3] = (byte) (sr.length & 0xFF);
            System.arraycopy(sr, 0, frame, 4, sr.length);
            synchronized (client.tcpOut) {
                client.tcpOut.write(frame);
                client.tcpOut.flush();
            }
        } else if (client.udpSocket != null) {
            DatagramPacket dp = new DatagramPacket(sr, sr.length, client.udpAddr, client.udpPort + 1);
            client.udpSocket.send(dp);
        }
    }

    private static void writeIntBE(byte[] buf, int off, int val) {
        buf[off]     = (byte) ((val >>> 24) & 0xFF);
        buf[off + 1] = (byte) ((val >>> 16) & 0xFF);
        buf[off + 2] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 3] = (byte) (val & 0xFF);
    }

    private void sendNaluRtp(RtspClient client, byte[] nalu, long ts, boolean markerAtEnd,
                             ByteArrayOutputStream tcpBatch) throws IOException {
        final int maxPayload = 1380;
        if (nalu.length <= maxPayload) {
            byte[] rtp = buildRtpPacket(client, nalu, 0, nalu.length, ts, markerAtEnd, false, (byte) 0, (byte) 0);
            deliverRtp(client, rtp, tcpBatch);
        } else {
            // RFC 6184 FU-A Fragmentation
            byte nalHeader = nalu[0];
            byte fuIndicator = (byte) ((nalHeader & 0xE0) | 28);
            int nalType = nalHeader & 0x1F;
            int offset = 1;
            int remaining = nalu.length - 1;
            while (remaining > 0) {
                int chunkLen = Math.min(maxPayload - 2, remaining);
                boolean isStart = (offset == 1);
                boolean isEnd = (remaining == chunkLen);
                byte fuHeader = (byte) (nalType | (isStart ? 0x80 : 0) | (isEnd ? 0x40 : 0));
                byte[] rtp = buildRtpPacket(client, nalu, offset, chunkLen, ts, isEnd && markerAtEnd, true, fuIndicator, fuHeader);
                deliverRtp(client, rtp, tcpBatch);
                offset += chunkLen;
                remaining -= chunkLen;
            }
        }
    }

    private byte[] buildRtpPacket(RtspClient client, byte[] data, int offset, int len, long ts,
                                  boolean marker, boolean isFuA, byte fuInd, byte fuHdr) {
        int payloadLen = len + (isFuA ? 2 : 0);
        byte[] pkt = new byte[12 + payloadLen];
        int seq = client.seqNum++ & 0xFFFF;
        pkt[0] = (byte) 0x80; // V=2
        pkt[1] = (byte) ((marker ? 0x80 : 0) | 96); // PT=96 (H264)
        pkt[2] = (byte) ((seq >> 8) & 0xFF);
        pkt[3] = (byte) (seq & 0xFF);
        pkt[4] = (byte) ((ts >> 24) & 0xFF);
        pkt[5] = (byte) ((ts >> 16) & 0xFF);
        pkt[6] = (byte) ((ts >> 8) & 0xFF);
        pkt[7] = (byte) (ts & 0xFF);
        pkt[8] = (byte) ((client.ssrc >> 24) & 0xFF);
        pkt[9] = (byte) ((client.ssrc >> 16) & 0xFF);
        pkt[10] = (byte) ((client.ssrc >> 8) & 0xFF);
        pkt[11] = (byte) (client.ssrc & 0xFF);

        int pos = 12;
        if (isFuA) {
            pkt[pos++] = fuInd;
            pkt[pos++] = fuHdr;
        }
        System.arraycopy(data, offset, pkt, pos, len);
        return pkt;
    }

    private void deliverRtp(RtspClient client, byte[] rtp, ByteArrayOutputStream tcpBatch) throws IOException {
        client.rtpPacketCount++;
        client.rtpOctetCount += Math.max(0, rtp.length - 12);
        if (client.useTcpInterleaved) {
            if (tcpBatch != null) {
                tcpBatch.write('$');
                tcpBatch.write(client.interleavedChannel & 0xFF);
                tcpBatch.write((rtp.length >> 8) & 0xFF);
                tcpBatch.write(rtp.length & 0xFF);
                tcpBatch.write(rtp, 0, rtp.length);
            } else {
                synchronized (client.tcpOut) {
                    byte[] hdr = new byte[]{
                            '$',
                            (byte) (client.interleavedChannel & 0xFF),
                            (byte) ((rtp.length >> 8) & 0xFF),
                            (byte) (rtp.length & 0xFF)
                    };
                    client.tcpOut.write(hdr);
                    client.tcpOut.write(rtp);
                    client.tcpOut.flush();
                }
            }
        } else if (client.udpSocket != null) {
            DatagramPacket dp = new DatagramPacket(rtp, rtp.length, client.udpAddr, client.udpPort);
            client.udpSocket.send(dp);
        }
    }

    private void writeRtsp(OutputStream out, String text) throws IOException {
        synchronized (out) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private String buildSdp(String camId) {
        String ip = MultiStreamService.getLocalIpAddress();
        Fmp4Muxer.SpsPps spsPps = mProvider.getSpsPps(camId);
        String fmtp = "a=fmtp:96 packetization-mode=1";
        if (spsPps != null && spsPps.sps != null && spsPps.pps != null) {
            String spsB64 = Base64.encodeToString(spsPps.sps, Base64.NO_WRAP);
            String ppsB64 = Base64.encodeToString(spsPps.pps, Base64.NO_WRAP);
            String prof = spsPps.codecString.replace("avc1.", "");
            fmtp += "; profile-level-id=" + prof + "; sprop-parameter-sets=" + spsB64 + "," + ppsB64;
        }
        return "v=0\r\n" +
                "o=- 0 0 IN IP4 " + ip + "\r\n" +
                "s=Kandao Cam " + camId + "\r\n" +
                "c=IN IP4 0.0.0.0\r\n" +
                "t=0 0\r\n" +
                "m=video 0 RTP/AVP 96\r\n" +
                "a=rtpmap:96 H264/90000\r\n" +
                fmtp + "\r\n" +
                "a=control:trackID=0\r\n";
    }

    private static String extractCameraIdFromUri(String uri) {
        if (uri == null) return null;
        int idx = uri.indexOf("/cam");
        if (idx >= 0) {
            String rest = uri.substring(idx + 4);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < rest.length(); i++) {
                char c = rest.charAt(i);
                if (Character.isDigit(c)) sb.append(c);
                else break;
            }
            if (sb.length() > 0) return sb.toString();
        }
        return null;
    }

    private static int parseInterleaved(String transport) {
        int idx = transport.indexOf("interleaved=");
        if (idx >= 0) {
            String sub = transport.substring(idx + 12);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < sub.length(); i++) {
                if (Character.isDigit(sub.charAt(i))) sb.append(sub.charAt(i));
                else break;
            }
            if (sb.length() > 0) {
                try { return Integer.parseInt(sb.toString()); } catch (Exception ignored) {}
            }
        }
        return 0;
    }

    private static int parseClientPort(String transport) {
        int idx = transport.indexOf("client_port=");
        if (idx >= 0) {
            String sub = transport.substring(idx + 12);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < sub.length(); i++) {
                if (Character.isDigit(sub.charAt(i))) sb.append(sub.charAt(i));
                else break;
            }
            if (sb.length() > 0) {
                try { return Integer.parseInt(sb.toString()); } catch (Exception ignored) {}
            }
        }
        return 50000;
    }
}
