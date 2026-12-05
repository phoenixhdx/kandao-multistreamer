package com.kandao.multistreamer;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Locale;
import java.util.UUID;

/**
 * Respondedor SSDP / UPnP (Basic Device 1.0) para que Windows descubra la cámara
 * en "Red" y al hacerle doble click abra directamente la URL de configuración web
 * mediante <presentationURL>.
 */
public class SsdpResponder {

    private static final String SSDP_ADDR = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final String DEVICE_TYPE = "urn:schemas-upnp-org:device:Basic:1";

    private final Context mContext;
    private final int mWebPort;
    private final String mUuid;
    private final WebServer.Controller mController;

    private volatile boolean mRunning = false;
    private MulticastSocket mMulticastSocket;
    private WifiManager.MulticastLock mMulticastLock;
    private Thread mListenThread;
    private Thread mNotifyThread;

    public SsdpResponder(Context context, int webPort, WebServer.Controller controller) {
        this.mContext = context.getApplicationContext();
        this.mWebPort = webPort;
        this.mController = controller;
        // UUID determinístico basado en el nombre del paquete para que Windows no duplique el dispositivo
        this.mUuid = UUID.nameUUIDFromBytes("kandao-multistreamer-upnp-v1".getBytes(StandardCharsets.UTF_8)).toString();
    }

    public String getUuid() {
        return mUuid;
    }

    public String buildDeviceXml(String friendlyName, String ip) {
        String baseUrl = "http://" + ip + ":" + mWebPort;
        String safeName = escapeXml(friendlyName != null && !friendlyName.isEmpty() ? friendlyName : "Kandao-MultiStreamer");
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">\n" +
                "  <specVersion><major>1</major><minor>0</minor></specVersion>\n" +
                "  <URLBase>" + baseUrl + "/</URLBase>\n" +
                "  <device>\n" +
                "    <deviceType>" + DEVICE_TYPE + "</deviceType>\n" +
                "    <friendlyName>" + safeName + "</friendlyName>\n" +
                "    <manufacturer>Kandao</manufacturer>\n" +
                "    <manufacturerURL>" + baseUrl + "/</manufacturerURL>\n" +
                "    <modelDescription>Kandao Meeting Pro Multi-Camera Streamer</modelDescription>\n" +
                "    <modelName>Kandao Meeting Pro</modelName>\n" +
                "    <modelNumber>MultiStreamer-1.0</modelNumber>\n" +
                "    <serialNumber>KANDAO-MULTI-01</serialNumber>\n" +
                "    <UDN>uuid:" + mUuid + "</UDN>\n" +
                "    <presentationURL>" + baseUrl + "/</presentationURL>\n" +
                "  </device>\n" +
                "</root>\n";
    }

    public void start() {
        if (mRunning) return;
        mRunning = true;
        try {
            WifiManager wm = (WifiManager) mContext.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                mMulticastLock = wm.createMulticastLock("KandaoMultiStreamerSSDP");
                mMulticastLock.setReferenceCounted(false);
                mMulticastLock.acquire();
            }
        } catch (Throwable ignored) {}

        mListenThread = new Thread(this::listenLoop, "SsdpListen");
        mListenThread.start();

        mNotifyThread = new Thread(this::notifyLoop, "SsdpNotify");
        mNotifyThread.start();
    }

    public void stop() {
        mRunning = false;
        sendNotify("ssdp:byebye");
        if (mMulticastSocket != null) {
            try { mMulticastSocket.close(); } catch (Exception ignored) {}
            mMulticastSocket = null;
        }
        if (mMulticastLock != null && mMulticastLock.isHeld()) {
            try { mMulticastLock.release(); } catch (Exception ignored) {}
            mMulticastLock = null;
        }
    }

    private void listenLoop() {
        try {
            InetAddress group = InetAddress.getByName(SSDP_ADDR);
            mMulticastSocket = new MulticastSocket(null);
            mMulticastSocket.setReuseAddress(true);
            mMulticastSocket.bind(new InetSocketAddress(SSDP_PORT));

            boolean joinedAny = false;
            try {
                for (Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces(); en.hasMoreElements(); ) {
                    NetworkInterface ni = en.nextElement();
                    if (!ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()) continue;
                    String name = ni.getName() != null ? ni.getName().toLowerCase(Locale.US) : "";
                    if (name.startsWith("p2p") || name.startsWith("dummy")) continue;
                    try {
                        mMulticastSocket.joinGroup(new InetSocketAddress(group, SSDP_PORT), ni);
                        joinedAny = true;
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
            if (!joinedAny) {
                mMulticastSocket.joinGroup(group);
            }

            mController.log("[+] UPnP/SSDP activo (Windows Red -> doble click abre http://"
                    + MultiStreamService.getLocalIpAddress() + ":" + mWebPort + "/)");

            byte[] buf = new byte[2048];
            while (mRunning && !mMulticastSocket.isClosed()) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                mMulticastSocket.receive(packet);
                String msg = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                if (msg.startsWith("M-SEARCH")) {
                    handleSearch(msg, packet.getAddress(), packet.getPort());
                }
            }
        } catch (Exception e) {
            if (mRunning) {
                mController.log("[-] SSDP listen error: " + e.getMessage());
            }
        }
    }

    private void handleSearch(String msg, InetAddress requesterAddr, int requesterPort) {
        String upper = msg.toUpperCase(Locale.US);
        String st = null;
        if (upper.contains("SSDP:ALL")) {
            st = "upnp:rootdevice";
        } else if (upper.contains("UPNP:ROOTDEVICE")) {
            st = "upnp:rootdevice";
        } else if (upper.contains("URN:SCHEMAS-UPNP-ORG:DEVICE:BASIC:1")) {
            st = DEVICE_TYPE;
        } else if (upper.contains(("UUID:" + mUuid).toUpperCase(Locale.US))) {
            st = "uuid:" + mUuid;
        }
        if (st == null) return;

        String ip = MultiStreamService.getLocalIpAddress();
        if ("0.0.0.0".equals(ip)) return;

        String usn = st.startsWith("uuid:") ? ("uuid:" + mUuid) : ("uuid:" + mUuid + "::" + st);
        String response = "HTTP/1.1 200 OK\r\n" +
                "CACHE-CONTROL: max-age=1800\r\n" +
                "EXT:\r\n" +
                "LOCATION: http://" + ip + ":" + mWebPort + "/upnp/device.xml\r\n" +
                "SERVER: Android/10 UPnP/1.1 KandaoMultiStreamer/1.0\r\n" +
                "ST: " + st + "\r\n" +
                "USN: " + usn + "\r\n\r\n";

        try (DatagramSocket replySocket = new DatagramSocket()) {
            byte[] data = response.getBytes(StandardCharsets.UTF_8);
            replySocket.send(new DatagramPacket(data, data.length, requesterAddr, requesterPort));
        } catch (Exception ignored) {}
    }

    private void notifyLoop() {
        // Enviar anuncios ssdp:alive periódicamente para que Windows descubra el equipo automáticamente
        while (mRunning) {
            sendNotify("ssdp:alive");
            try {
                Thread.sleep(45000);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private void sendNotify(String nts) {
        String ip = MultiStreamService.getLocalIpAddress();
        if ("0.0.0.0".equals(ip)) return;

        String[] targets = new String[]{"upnp:rootdevice", "uuid:" + mUuid, DEVICE_TYPE};
        try (DatagramSocket sock = new DatagramSocket()) {
            InetAddress group = InetAddress.getByName(SSDP_ADDR);
            for (String nt : targets) {
                String usn = nt.startsWith("uuid:") ? nt : ("uuid:" + mUuid + "::" + nt);
                String msg = "NOTIFY * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "CACHE-CONTROL: max-age=1800\r\n" +
                        "LOCATION: http://" + ip + ":" + mWebPort + "/upnp/device.xml\r\n" +
                        "NT: " + nt + "\r\n" +
                        "NTS: " + nts + "\r\n" +
                        "SERVER: Android/10 UPnP/1.1 KandaoMultiStreamer/1.0\r\n" +
                        "USN: " + usn + "\r\n\r\n";
                byte[] data = msg.getBytes(StandardCharsets.UTF_8);
                sock.send(new DatagramPacket(data, data.length, group, SSDP_PORT));
            }
        } catch (Exception ignored) {}
    }

    private static String escapeXml(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
