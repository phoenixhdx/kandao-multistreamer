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
        int getRtspQueueSize();
        boolean isRtcpSrEnabled();
        boolean isAudioEnabled();
        int getAudioSampleRate();
        int getAudioChannels();
        String getAudioConfigHex();
        void log(String msg);
    }

    public static class RtspClient {
        final String cameraId;
        final String sessionId;
        final Socket socket;
        final OutputStream tcpOut;

        // Track 0: Video H.264
        final boolean videoTcp;
        final int videoInterleavedCh;
        final InetAddress udpAddr;
        final int videoUdpPort;
        final DatagramSocket videoUdpSocket;

        // Track 1: Audio AAC (opcional)
        final boolean audioEnabled;
        final boolean audioTcp;
        final int audioInterleavedCh;
        final int audioUdpPort;
        final DatagramSocket audioUdpSocket;

        final int ssrc = new Random().nextInt();
        int seqNum = new Random().nextInt(30000);
        long rtpTimestamp = 0;
        long rtpPacketCount = 0;
        long rtpOctetCount = 0;
        long lastRtcpSrMs = 0;
        long rtpBasePtsUs = -1;
        long lastVideoTsUs = -1;
        long rtpBaseRandom = (new Random().nextInt() & 0x7FFFFFFFL);

        final int audioSsrc = new Random().nextInt();
        int audioSeqNum = new Random().nextInt(30000);
        long audioRtpTimestamp = 0;
        long audioPacketCount = 0;
        long audioOctetCount = 0;
        long lastAudioRtcpSrMs = 0;
        long audioBasePtsUs = -1;
        long lastAudioTsUs = -1;
        long audioBaseRandom = (new Random().nextInt() & 0x7FFFFFFFL);

        volatile boolean playing = false;
        volatile boolean active = true;
        volatile boolean waitingForKeyframe = true;
        final ArrayBlockingQueue<FrameItem> queue;
        final ArrayBlockingQueue<AudioItem> audioQueue = new ArrayBlockingQueue<>(16);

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

        static class AudioItem {
            final byte[] aacAu;
            final long ptsUs;
            final long captureNtpUs;
            AudioItem(byte[] aacAu, long ptsUs, long captureNtpUs) {
                this.aacAu = aacAu;
                this.ptsUs = ptsUs;
                this.captureNtpUs = captureNtpUs;
            }
        }

        RtspClient(String cameraId, String sessionId, Socket socket, OutputStream tcpOut,
                   boolean videoTcp, int videoInterleavedCh,
                   InetAddress udpAddr, int videoUdpPort, DatagramSocket videoUdpSocket,
                   boolean audioEnabled, boolean audioTcp, int audioInterleavedCh,
                   int audioUdpPort, DatagramSocket audioUdpSocket,
                   int videoQueueCapacity) {
            this.cameraId = cameraId;
            this.sessionId = sessionId;
            this.socket = socket;
            this.tcpOut = tcpOut;
            this.videoTcp = videoTcp;
            this.videoInterleavedCh = videoInterleavedCh;
            this.udpAddr = udpAddr;
            this.videoUdpPort = videoUdpPort;
            this.videoUdpSocket = videoUdpSocket;
            this.audioEnabled = audioEnabled;
            this.audioTcp = audioTcp;
            this.audioInterleavedCh = audioInterleavedCh;
            this.audioUdpPort = audioUdpPort;
            this.audioUdpSocket = audioUdpSocket;
            this.queue = new ArrayBlockingQueue<>(Math.max(2, Math.min(24, videoQueueCapacity)));
        }

        boolean offer(byte[] annexB, boolean isKey, long ptsUs, long captureNtpUs) {
            if (!active || !playing) return false;
            if (waitingForKeyframe) {
                if (!isKey) return false;
                waitingForKeyframe = false;
            }
            FrameItem item = new FrameItem(annexB, isKey, ptsUs, captureNtpUs);
            if (!queue.offer(item)) {
                queue.clear();
                if (isKey) {
                    queue.offer(item);
                    return false;
                } else {
                    waitingForKeyframe = true;
                    return true;
                }
            }
            return false;
        }

        void offerAudio(byte[] aacAu, long ptsUs, long captureNtpUs) {
            if (!active || !playing || !audioEnabled) return;
            AudioItem item = new AudioItem(aacAu, ptsUs, captureNtpUs);
            if (!audioQueue.offer(item)) {
                audioQueue.poll();
                audioQueue.offer(item);
            }
        }

        void close() {
            active = false;
            playing = false;
            if (videoUdpSocket != null) {
                try { videoUdpSocket.close(); } catch (Exception ignored) {}
            }
            if (audioUdpSocket != null) {
                try { audioUdpSocket.close(); } catch (Exception ignored) {}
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

    /**
     * Llamado por AudioEncoder cada vez que produce un Access Unit AAC-LC.
     */
    public void onAacFrame(byte[] aacAu, long presentationTimeUs) {
        if (!mRunning || mClients.isEmpty() || aacAu == null || aacAu.length == 0) return;
        long ntpUs = mProvider.getNtpTimeUs();
        for (RtspClient client : mClients) {
            if (client.active && client.playing && client.audioEnabled) {
                client.offerAudio(aacAu, presentationTimeUs, ntpUs);
            }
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
            boolean videoTcp = true;
            int videoInterleavedCh = 0;
            int videoClientUdpPort = 50000;
            DatagramSocket videoUdpSock = null;

            boolean audioSetup = false;
            boolean audioTcp = true;
            int audioInterleavedCh = 2;
            int audioClientUdpPort = 50002;
            DatagramSocket audioUdpSock = null;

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
                    boolean isAudioTrack = uri.contains("trackID=1");
                    boolean reqTcp = transport.toUpperCase(Locale.US).contains("TCP");
                    if (isAudioTrack) {
                        audioSetup = true;
                        if (reqTcp) {
                            audioTcp = true;
                            audioInterleavedCh = parseInterleaved(transport, 2);
                            writeRtsp(out, "RTSP/1.0 200 OK\r\n" +
                                    "CSeq: " + cseq + "\r\n" +
                                    "Transport: RTP/AVP/TCP;unicast;interleaved=" + audioInterleavedCh + "-" + (audioInterleavedCh + 1) + "\r\n" +
                                    "Session: " + sessionId + ";timeout=60\r\n\r\n");
                        } else {
                            audioTcp = false;
                            audioClientUdpPort = parseClientPort(transport);
                            if (audioUdpSock == null) audioUdpSock = new DatagramSocket();
                            int serverPort = audioUdpSock.getLocalPort();
                            writeRtsp(out, "RTSP/1.0 200 OK\r\n" +
                                    "CSeq: " + cseq + "\r\n" +
                                    "Transport: RTP/AVP;unicast;client_port=" + audioClientUdpPort + "-" + (audioClientUdpPort + 1) +
                                    ";server_port=" + serverPort + "-" + (serverPort + 1) + "\r\n" +
                                    "Session: " + sessionId + ";timeout=60\r\n\r\n");
                        }
                    } else {
                        if (reqTcp) {
                            videoTcp = true;
                            videoInterleavedCh = parseInterleaved(transport, 0);
                            writeRtsp(out, "RTSP/1.0 200 OK\r\n" +
                                    "CSeq: " + cseq + "\r\n" +
                                    "Transport: RTP/AVP/TCP;unicast;interleaved=" + videoInterleavedCh + "-" + (videoInterleavedCh + 1) + "\r\n" +
                                    "Session: " + sessionId + ";timeout=60\r\n\r\n");
                        } else {
                            videoTcp = false;
                            videoClientUdpPort = parseClientPort(transport);
                            if (videoUdpSock == null) videoUdpSock = new DatagramSocket();
                            int serverPort = videoUdpSock.getLocalPort();
                            writeRtsp(out, "RTSP/1.0 200 OK\r\n" +
                                    "CSeq: " + cseq + "\r\n" +
                                    "Transport: RTP/AVP;unicast;client_port=" + videoClientUdpPort + "-" + (videoClientUdpPort + 1) +
                                    ";server_port=" + serverPort + "-" + (serverPort + 1) + "\r\n" +
                                    "Session: " + sessionId + ";timeout=60\r\n\r\n");
                        }
                    }
                } else if ("PLAY".equals(method)) {
                    writeRtsp(out, "RTSP/1.0 200 OK\r\n" +
                            "CSeq: " + cseq + "\r\n" +
                            "Session: " + sessionId + "\r\n" +
                            "Range: npt=0.000-\r\n\r\n");

                    if (activeClient == null) {
                        activeClient = new RtspClient(selectedCam, sessionId, socket, out,
                                videoTcp, videoInterleavedCh, socket.getInetAddress(), videoClientUdpPort, videoUdpSock,
                                audioSetup && mProvider.isAudioEnabled(), audioTcp, audioInterleavedCh,
                                audioClientUdpPort, audioUdpSock, mProvider.getRtspQueueSize());
                        activeClient.playing = true;
                        mClients.add(activeClient);
                        mProvider.log("[+] Cliente RTSP conectado a /cam" + selectedCam + " (" +
                                (videoTcp ? "TCP" : "UDP") + (activeClient.audioEnabled ? "+AAC" : "") + ") desde " + socket.getRemoteSocketAddress());
                        mProvider.requestSyncFrame(selectedCam);
                        final RtspClient clientRef = activeClient;
                        new Thread(() -> sendRtpLoop(clientRef), "RtspVideo-" + selectedCam).start();
                        if (clientRef.audioEnabled) {
                            new Thread(() -> sendAudioRtpLoop(clientRef), "RtspAudio-" + selectedCam).start();
                        }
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
        ByteArrayOutputStream tcpBatch = client.videoTcp ? new ByteArrayOutputStream(65536) : null;
        try {
            while (mRunning && client.active && client.playing) {
                RtspClient.FrameItem item = client.queue.poll(2, TimeUnit.SECONDS);
                if (item == null) continue;

                // Usar captureNtpUs (reloj monotónico anclado a NTP) como fuente única de verdad
                // tanto para rtpTimestamp (90 kHz) como para RTCP Sender Report (RFC 3550),
                // evitando deriva o saltos del presentationTimeUs interno de MediaCodec.
                long tsUs = item.captureNtpUs > 0 ? item.captureNtpUs : (System.nanoTime() / 1000L);
                if (client.rtpBasePtsUs < 0) {
                    client.rtpBasePtsUs = tsUs;
                } else if (tsUs <= client.lastVideoTsUs) {
                    tsUs = client.lastVideoTsUs + 1000L;
                }
                client.lastVideoTsUs = tsUs;
                long relUs = tsUs - client.rtpBasePtsUs;
                client.rtpTimestamp = (client.rtpBaseRandom + ((relUs * 90L) / 1000L)) & 0xFFFFFFFFL;

                // Emitir RTCP Sender Report (RFC 3550) con timestamp NTP de 64 bits al iniciar y cada 1s
                long nowMs = android.os.SystemClock.elapsedRealtime();
                if (mProvider.isRtcpSrEnabled() && (client.lastRtcpSrMs == 0 || (nowMs - client.lastRtcpSrMs) >= 1000)) {
                    sendRtcpSenderReport(client.tcpOut, client.videoTcp, client.videoInterleavedCh + 1,
                            client.videoUdpSocket, client.udpAddr, client.videoUdpPort + 1,
                            client.ssrc, tsUs, client.rtpTimestamp,
                            client.rtpPacketCount, client.rtpOctetCount);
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
     * Envía paquetes RTP de audio AAC-LC (RFC 3640 mode=AAC-hbr, PT=97) + RTCP SR NTP.
     */
    private void sendAudioRtpLoop(RtspClient client) {
        int sampleRate = Math.max(8000, mProvider.getAudioSampleRate());
        try {
            while (mRunning && client.active && client.playing && client.audioEnabled) {
                RtspClient.AudioItem item = client.audioQueue.poll(2, TimeUnit.SECONDS);
                if (item == null) continue;

                // Misma base NTP monotónica que video para sincronización exacta A/V vía RTCP SR
                long tsUs = item.captureNtpUs > 0 ? item.captureNtpUs : (System.nanoTime() / 1000L);
                if (client.audioBasePtsUs < 0) {
                    client.audioBasePtsUs = tsUs;
                } else if (tsUs <= client.lastAudioTsUs) {
                    tsUs = client.lastAudioTsUs + 1000L;
                }
                client.lastAudioTsUs = tsUs;
                long relUs = tsUs - client.audioBasePtsUs;
                client.audioRtpTimestamp = (client.audioBaseRandom + ((relUs * sampleRate) / 1_000_000L)) & 0xFFFFFFFFL;

                long nowMs = android.os.SystemClock.elapsedRealtime();
                if (mProvider.isRtcpSrEnabled() && (client.lastAudioRtcpSrMs == 0 || (nowMs - client.lastAudioRtcpSrMs) >= 1000)) {
                    sendRtcpSenderReport(client.tcpOut, client.audioTcp, client.audioInterleavedCh + 1,
                            client.audioUdpSocket, client.udpAddr, client.audioUdpPort + 1,
                            client.audioSsrc, tsUs, client.audioRtpTimestamp,
                            client.audioPacketCount, client.audioOctetCount);
                    client.lastAudioRtcpSrMs = nowMs;
                }

                byte[] au = item.aacAu;
                int payloadLen = 4 + au.length;
                byte[] pkt = new byte[12 + payloadLen];
                int seq = client.audioSeqNum++ & 0xFFFF;
                pkt[0] = (byte) 0x80;          // V=2
                pkt[1] = (byte) (0x80 | 97);   // M=1, PT=97 (AAC)
                pkt[2] = (byte) ((seq >> 8) & 0xFF);
                pkt[3] = (byte) (seq & 0xFF);
                writeIntBE(pkt, 4, (int) (client.audioRtpTimestamp & 0xFFFFFFFFL));
                writeIntBE(pkt, 8, client.audioSsrc);
                // RFC 3640 AU-headers-length (16 bits = 0x0010) + 1 AU-header (13-bit size + 3-bit index=0)
                pkt[12] = 0x00;
                pkt[13] = 0x10;
                int auHdr = (au.length << 3) & 0xFFF8;
                pkt[14] = (byte) ((auHdr >> 8) & 0xFF);
                pkt[15] = (byte) (auHdr & 0xFF);
                System.arraycopy(au, 0, pkt, 16, au.length);

                client.audioPacketCount++;
                client.audioOctetCount += payloadLen;

                if (client.audioTcp) {
                    byte[] frame = new byte[4 + pkt.length];
                    frame[0] = '$';
                    frame[1] = (byte) (client.audioInterleavedCh & 0xFF);
                    frame[2] = (byte) ((pkt.length >> 8) & 0xFF);
                    frame[3] = (byte) (pkt.length & 0xFF);
                    System.arraycopy(pkt, 0, frame, 4, pkt.length);
                    synchronized (client.tcpOut) {
                        client.tcpOut.write(frame);
                        client.tcpOut.flush();
                    }
                } else if (client.audioUdpSocket != null) {
                    DatagramPacket dp = new DatagramPacket(pkt, pkt.length, client.udpAddr, client.audioUdpPort);
                    client.audioUdpSocket.send(dp);
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Construye y envía un paquete RTCP Sender Report (PT=200, 28 bytes) asociando el
     * reloj NTP de 64 bits con el timestamp RTP para sincronización multi-cámara y A/V.
     */
    private void sendRtcpSenderReport(OutputStream tcpOut, boolean useTcp, int rtcpInterleavedCh,
                                      DatagramSocket udpSock, InetAddress udpAddr, int rtcpUdpPort,
                                      int ssrc, long unixUs, long rtpTs,
                                      long packetCount, long octetCount) throws IOException {
        long ntp64 = NtpClockSync.unixUsToNtp64(unixUs);
        byte[] sr = new byte[28];
        sr[0] = (byte) 0x80; // V=2, P=0, RC=0
        sr[1] = (byte) 200;  // PT=200 (SR)
        sr[2] = 0x00;
        sr[3] = 0x06;        // length = 6 (7 32-bit words - 1 = 28 bytes)
        writeIntBE(sr, 4, ssrc);
        writeIntBE(sr, 8, (int) ((ntp64 >>> 32) & 0xFFFFFFFFL));
        writeIntBE(sr, 12, (int) (ntp64 & 0xFFFFFFFFL));
        writeIntBE(sr, 16, (int) (rtpTs & 0xFFFFFFFFL));
        writeIntBE(sr, 20, (int) (packetCount & 0xFFFFFFFFL));
        writeIntBE(sr, 24, (int) (octetCount & 0xFFFFFFFFL));

        if (useTcp) {
            byte[] frame = new byte[4 + sr.length];
            frame[0] = '$';
            frame[1] = (byte) (rtcpInterleavedCh & 0xFF);
            frame[2] = (byte) ((sr.length >> 8) & 0xFF);
            frame[3] = (byte) (sr.length & 0xFF);
            System.arraycopy(sr, 0, frame, 4, sr.length);
            synchronized (tcpOut) {
                tcpOut.write(frame);
                tcpOut.flush();
            }
        } else if (udpSock != null) {
            DatagramPacket dp = new DatagramPacket(sr, sr.length, udpAddr, rtcpUdpPort);
            udpSock.send(dp);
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
        if (client.videoTcp) {
            if (tcpBatch != null) {
                tcpBatch.write('$');
                tcpBatch.write(client.videoInterleavedCh & 0xFF);
                tcpBatch.write((rtp.length >> 8) & 0xFF);
                tcpBatch.write(rtp.length & 0xFF);
                tcpBatch.write(rtp, 0, rtp.length);
            } else {
                synchronized (client.tcpOut) {
                    byte[] hdr = new byte[]{
                            '$',
                            (byte) (client.videoInterleavedCh & 0xFF),
                            (byte) ((rtp.length >> 8) & 0xFF),
                            (byte) (rtp.length & 0xFF)
                    };
                    client.tcpOut.write(hdr);
                    client.tcpOut.write(rtp);
                    client.tcpOut.flush();
                }
            }
        } else if (client.videoUdpSocket != null) {
            DatagramPacket dp = new DatagramPacket(rtp, rtp.length, client.udpAddr, client.videoUdpPort);
            client.videoUdpSocket.send(dp);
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
        StringBuilder sdp = new StringBuilder();
        sdp.append("v=0\r\n")
                .append("o=- 0 0 IN IP4 ").append(ip).append("\r\n")
                .append("s=Kandao Cam ").append(camId).append("\r\n")
                .append("c=IN IP4 0.0.0.0\r\n")
                .append("t=0 0\r\n")
                .append("m=video 0 RTP/AVP 96\r\n")
                .append("a=rtpmap:96 H264/90000\r\n")
                .append(fmtp).append("\r\n")
                .append("a=control:trackID=0\r\n");

        if (mProvider.isAudioEnabled()) {
            int sr = mProvider.getAudioSampleRate();
            int ch = mProvider.getAudioChannels();
            String cfgHex = mProvider.getAudioConfigHex();
            sdp.append("m=audio 0 RTP/AVP 97\r\n")
                    .append("a=rtpmap:97 mpeg4-generic/").append(sr).append("/").append(ch).append("\r\n")
                    .append("a=fmtp:97 streamtype=5; profile-level-id=1; mode=AAC-hbr; ")
                    .append("sizelength=13; indexlength=3; indexdeltalength=3; config=").append(cfgHex).append("\r\n")
                    .append("a=control:trackID=1\r\n");
        }
        return sdp.toString();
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

    private static int parseInterleaved(String transport, int defaultCh) {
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
        return defaultCh;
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
