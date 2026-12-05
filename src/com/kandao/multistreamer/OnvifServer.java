package com.kandao.multistreamer;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Enumeration;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/**
 * Módulo ONVIF Profile S (WS-Discovery UDP :3702 + SOAP Device/Media Service)
 * exponiendo las dos cámaras raw ojo de pez de la Kandao (Cámara 2 y Cámara 3)
 * como dos perfiles ONVIF (Profile_Cam2 -> rtsp://ip:8554/cam2 y Profile_Cam3 -> rtsp://ip:8554/cam3).
 */
public class OnvifServer {

    private static final String WSD_ADDR = "239.255.255.250";
    private static final int WSD_PORT = 3702;

    private final int mHttpPort;
    private final int mRtspPort;
    private final String mUuid;
    private final WebServer.Controller mController;

    private volatile boolean mRunning = false;
    private MulticastSocket mWsdSocket;

    public OnvifServer(int httpPort, int rtspPort, WebServer.Controller controller) {
        this.mHttpPort = httpPort;
        this.mRtspPort = rtspPort;
        this.mController = controller;
        this.mUuid = UUID.nameUUIDFromBytes("kandao-onvif-dual-fisheye-v1".getBytes(StandardCharsets.UTF_8)).toString();
    }

    public void start() {
        if (mRunning) return;
        mRunning = true;
        new Thread(this::wsDiscoveryLoop, "OnvifWsDiscovery").start();
    }

    public void stop() {
        mRunning = false;
        if (mWsdSocket != null) {
            try { mWsdSocket.close(); } catch (Exception ignored) {}
            mWsdSocket = null;
        }
    }

    private void wsDiscoveryLoop() {
        try {
            InetAddress group = InetAddress.getByName(WSD_ADDR);
            mWsdSocket = new MulticastSocket(null);
            mWsdSocket.setReuseAddress(true);
            mWsdSocket.bind(new InetSocketAddress(WSD_PORT));

            boolean joined = false;
            try {
                for (Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces(); en.hasMoreElements(); ) {
                    NetworkInterface ni = en.nextElement();
                    if (!ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()) continue;
                    String name = ni.getName() != null ? ni.getName().toLowerCase(Locale.US) : "";
                    if (name.startsWith("p2p") || name.startsWith("dummy")) continue;
                    try {
                        mWsdSocket.joinGroup(new InetSocketAddress(group, WSD_PORT), ni);
                        joined = true;
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
            if (!joined) {
                mWsdSocket.joinGroup(group);
            }

            mController.log("[+] ONVIF WS-Discovery activo (UDP :3702) -> http://"
                    + MultiStreamService.getLocalIpAddress() + ":" + mHttpPort + "/onvif/device_service");

            byte[] buf = new byte[4096];
            while (mRunning && !mWsdSocket.isClosed()) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                mWsdSocket.receive(pkt);
                String xml = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                if (xml.contains("Probe") && !xml.contains("ProbeMatches")) {
                    sendProbeMatch(xml, pkt.getAddress(), pkt.getPort());
                }
            }
        } catch (Exception e) {
            if (mRunning) {
                mController.log("[-] ONVIF WS-Discovery error: " + e.getMessage());
            }
        }
    }

    private void sendProbeMatch(String probeXml, InetAddress addr, int port) {
        String ip = MultiStreamService.getLocalIpAddress();
        if ("0.0.0.0".equals(ip)) return;

        String relatesTo = extractXmlValue(probeXml, "MessageID");
        if (relatesTo == null || relatesTo.isEmpty()) {
            relatesTo = "uuid:" + UUID.randomUUID();
        }
        String msgId = "uuid:" + UUID.randomUUID();
        String xaddr = "http://" + ip + ":" + mHttpPort + "/onvif/device_service";

        String reply = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<SOAP-ENV:Envelope xmlns:SOAP-ENV=\"http://www.w3.org/2003/05/soap-envelope\" " +
                "xmlns:wsa=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" " +
                "xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\" " +
                "xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\" " +
                "xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\">\n" +
                "  <SOAP-ENV:Header>\n" +
                "    <wsa:MessageID>" + msgId + "</wsa:MessageID>\n" +
                "    <wsa:RelatesTo>" + relatesTo + "</wsa:RelatesTo>\n" +
                "    <wsa:To>http://schemas.xmlsoap.org/ws/2004/08/addressing/role/anonymous</wsa:To>\n" +
                "    <wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches</wsa:Action>\n" +
                "  </SOAP-ENV:Header>\n" +
                "  <SOAP-ENV:Body>\n" +
                "    <d:ProbeMatches>\n" +
                "      <d:ProbeMatch>\n" +
                "        <wsa:EndpointReference><wsa:Address>urn:uuid:" + mUuid + "</wsa:Address></wsa:EndpointReference>\n" +
                "        <d:Types>dn:NetworkVideoTransmitter tds:Device</d:Types>\n" +
                "        <d:Scopes>onvif://www.onvif.org/type/video_encoder onvif://www.onvif.org/Profile/Streaming " +
                "onvif://www.onvif.org/hardware/KandaoMeetingPro onvif://www.onvif.org/name/Kandao-DualFisheye</d:Scopes>\n" +
                "        <d:XAddrs>" + xaddr + "</d:XAddrs>\n" +
                "        <d:MetadataVersion>1</d:MetadataVersion>\n" +
                "      </d:ProbeMatch>\n" +
                "    </d:ProbeMatches>\n" +
                "  </SOAP-ENV:Body>\n" +
                "</SOAP-ENV:Envelope>";

        try (DatagramSocket sock = new DatagramSocket()) {
            byte[] data = reply.getBytes(StandardCharsets.UTF_8);
            sock.send(new DatagramPacket(data, data.length, addr, port));
        } catch (Exception ignored) {}
    }

    /**
     * Procesa peticiones SOAP a /onvif/device_service y /onvif/media_service.
     */
    public String handleSoapRequest(String path, String soapXml, StreamerConfig cfg) {
        String ip = MultiStreamService.getLocalIpAddress();
        int width = cfg != null ? cfg.width : 1920;
        int height = cfg != null ? cfg.height : 1080;
        int fps = cfg != null ? cfg.fps : 25;
        int bitrateKbps = (cfg != null ? cfg.bitrateMbps : 3) * 1000;

        if (soapXml == null) soapXml = "";

        if (soapXml.contains("GetSystemDateAndTime")) {
            return wrapSoap(buildGetSystemDateAndTime());
        }
        if (soapXml.contains("GetNTP")) {
            String ntpHost = (cfg != null && cfg.ntpServer != null && !cfg.ntpServer.isEmpty())
                    ? cfg.ntpServer : "pool.ntp.org";
            boolean isIp = ntpHost.matches("\\d+\\.\\d+\\.\\d+\\.\\d+");
            String hostXml = isIp
                    ? "<tt:Type>IPv4</tt:Type><tt:IPv4Address>" + ntpHost + "</tt:IPv4Address>"
                    : "<tt:Type>DNS</tt:Type><tt:DNSname>" + ntpHost + "</tt:DNSname>";
            return wrapSoap(
                    "<tds:GetNTPResponse><tds:NTPInformation>" +
                            "<tt:FromDHCP>false</tt:FromDHCP>" +
                            "<tt:NTPManual>" + hostXml + "</tt:NTPManual>" +
                    "</tds:NTPInformation></tds:GetNTPResponse>");
        }
        if (soapXml.contains("SetNTP")) {
            String newHost = extractXmlValue(soapXml, "IPv4Address");
            if (newHost == null || newHost.isEmpty()) {
                newHost = extractXmlValue(soapXml, "DNSname");
            }
            if (newHost != null && !newHost.isEmpty()) {
                try {
                    org.json.JSONObject upd = new org.json.JSONObject();
                    upd.put("ntpServer", newHost);
                    mController.updateConfig(upd, false);
                } catch (Exception ignored) {}
            }
            return wrapSoap("<tds:SetNTPResponse/>");
        }
        if (soapXml.contains("GetDeviceInformation")) {
            return wrapSoap(
                    "<tds:GetDeviceInformationResponse>" +
                            "<tds:Manufacturer>Kandao</tds:Manufacturer>" +
                            "<tds:Model>Meeting Pro Dual-Fisheye (Cam2+Cam3)</tds:Model>" +
                            "<tds:FirmwareVersion>1.0-MultiStreamer</tds:FirmwareVersion>" +
                            "<tds:SerialNumber>KANDAO-DUAL-01</tds:SerialNumber>" +
                            "<tds:HardwareId>MT8788-IMX377x2</tds:HardwareId>" +
                    "</tds:GetDeviceInformationResponse>");
        }
        if (soapXml.contains("GetCapabilities")) {
            String devUrl = "http://" + ip + ":" + mHttpPort + "/onvif/device_service";
            String medUrl = "http://" + ip + ":" + mHttpPort + "/onvif/media_service";
            String ptzUrl = "http://" + ip + ":" + mHttpPort + "/onvif/ptz_service";
            return wrapSoap(
                    "<tds:GetCapabilitiesResponse><tds:Capabilities>" +
                            "<tt:Device><tt:XAddr>" + devUrl + "</tt:XAddr></tt:Device>" +
                            "<tt:Media><tt:XAddr>" + medUrl + "</tt:XAddr>" +
                            "<tt:StreamingCapabilities><tt:RTPMulticast>false</tt:RTPMulticast>" +
                            "<tt:RTP_TCP>true</tt:RTP_TCP><tt:RTP_RTSP_TCP>true</tt:RTP_RTSP_TCP></tt:StreamingCapabilities>" +
                            "</tt:Media>" +
                            "<tt:PTZ><tt:XAddr>" + ptzUrl + "</tt:XAddr></tt:PTZ>" +
                    "</tds:Capabilities></tds:GetCapabilitiesResponse>");
        }
        if (soapXml.contains("GetServices")) {
            String devUrl = "http://" + ip + ":" + mHttpPort + "/onvif/device_service";
            String medUrl = "http://" + ip + ":" + mHttpPort + "/onvif/media_service";
            String ptzUrl = "http://" + ip + ":" + mHttpPort + "/onvif/ptz_service";
            return wrapSoap(
                    "<tds:GetServicesResponse>" +
                            "<tds:Service><tds:Namespace>http://www.onvif.org/ver10/device/wsdl</tds:Namespace>" +
                            "<tds:XAddr>" + devUrl + "</tds:XAddr><tds:Version><tt:Major>2</tt:Major><tt:Minor>50</tt:Minor></tds:Version></tds:Service>" +
                            "<tds:Service><tds:Namespace>http://www.onvif.org/ver10/media/wsdl</tds:Namespace>" +
                            "<tds:XAddr>" + medUrl + "</tds:XAddr><tds:Version><tt:Major>2</tt:Major><tt:Minor>50</tt:Minor></tds:Version></tds:Service>" +
                            "<tds:Service><tds:Namespace>http://www.onvif.org/ver20/ptz/wsdl</tds:Namespace>" +
                            "<tds:XAddr>" + ptzUrl + "</tds:XAddr><tds:Version><tt:Major>2</tt:Major><tt:Minor>50</tt:Minor></tds:Version></tds:Service>" +
                    "</tds:GetServicesResponse>");
        }
        if (soapXml.contains("GetScopes")) {
            return wrapSoap(
                    "<tds:GetScopesResponse>" +
                            "<tds:Scopes><tt:ScopeDef>Fixed</tt:ScopeDef><tt:ScopeItem>onvif://www.onvif.org/type/video_encoder</tt:ScopeItem></tds:Scopes>" +
                            "<tds:Scopes><tt:ScopeDef>Fixed</tt:ScopeDef><tt:ScopeItem>onvif://www.onvif.org/Profile/Streaming</tt:ScopeItem></tds:Scopes>" +
                            "<tds:Scopes><tt:ScopeDef>Fixed</tt:ScopeDef><tt:ScopeItem>onvif://www.onvif.org/name/Kandao-DualFisheye</tt:ScopeItem></tds:Scopes>" +
                    "</tds:GetScopesResponse>");
        }
        if (soapXml.contains("GetNetworkInterfaces")) {
            return wrapSoap(
                    "<tds:GetNetworkInterfacesResponse><tds:NetworkInterfaces token=\"eth0\">" +
                            "<tt:Enabled>true</tt:Enabled>" +
                            "<tt:IPv4><tt:Enabled>true</tt:Enabled><tt:Config><tt:Manual>" +
                            "<tt:Address>" + ip + "</tt:Address><tt:PrefixLength>24</tt:PrefixLength>" +
                            "</tt:Manual><tt:DHCP>true</tt:DHCP></tt:Config></tt:IPv4>" +
                    "</tds:NetworkInterfaces></tds:GetNetworkInterfacesResponse>");
        }
        if (soapXml.contains("GetVideoSources")) {
            return wrapSoap(
                    "<trt:GetVideoSourcesResponse>" +
                            buildVideoSourceXml("VideoSource_2", width, height, fps) +
                            buildVideoSourceXml("VideoSource_3", width, height, fps) +
                    "</trt:GetVideoSourcesResponse>");
        }
        if (soapXml.contains("GetProfiles")) {
            return wrapSoap(
                    "<trt:GetProfilesResponse>" +
                            buildProfileXml("Profile_Cam2", "Fisheye_Cam2_Raw", "VideoSource_2", "VSC_2", "VEC_2", width, height, fps, bitrateKbps) +
                            buildProfileXml("Profile_Cam3", "Fisheye_Cam3_Raw", "VideoSource_3", "VSC_3", "VEC_3", width, height, fps, bitrateKbps) +
                    "</trt:GetProfilesResponse>");
        }
        if (soapXml.contains("GetProfile")) {
            boolean isCam3 = soapXml.contains("Profile_Cam3");
            String p = isCam3
                    ? buildProfileXml("Profile_Cam3", "Fisheye_Cam3_Raw", "VideoSource_3", "VSC_3", "VEC_3", width, height, fps, bitrateKbps)
                    : buildProfileXml("Profile_Cam2", "Fisheye_Cam2_Raw", "VideoSource_2", "VSC_2", "VEC_2", width, height, fps, bitrateKbps);
            return wrapSoap("<trt:GetProfileResponse>" + p.replace("trt:Profiles", "trt:Profile") + "</trt:GetProfileResponse>");
        }
        if (soapXml.contains("GetStreamUri")) {
            String camPath = soapXml.contains("Profile_Cam3") ? "cam3" : "cam2";
            String rtspUri = "rtsp://" + ip + ":" + mRtspPort + "/" + camPath;
            return wrapSoap(
                    "<trt:GetStreamUriResponse><trt:MediaUri>" +
                            "<tt:Uri>" + rtspUri + "</tt:Uri>" +
                            "<tt:InvalidAfterConnect>false</tt:InvalidAfterConnect>" +
                            "<tt:InvalidAfterReboot>false</tt:InvalidAfterReboot>" +
                            "<tt:Timeout>PT60S</tt:Timeout>" +
                    "</trt:MediaUri></trt:GetStreamUriResponse>");
        }
        if (soapXml.contains("GetSnapshotUri")) {
            String camId = soapXml.contains("Profile_Cam3") ? "3" : "2";
            String snapUri = "http://" + ip + ":" + mHttpPort + "/snapshot/" + camId + ".jpg";
            return wrapSoap(
                    "<trt:GetSnapshotUriResponse><trt:MediaUri>" +
                            "<tt:Uri>" + snapUri + "</tt:Uri>" +
                            "<tt:InvalidAfterConnect>false</tt:InvalidAfterConnect>" +
                            "<tt:InvalidAfterReboot>false</tt:InvalidAfterReboot>" +
                            "<tt:Timeout>PT60S</tt:Timeout>" +
                    "</trt:MediaUri></trt:GetSnapshotUriResponse>");
        }
        if (soapXml.contains("GetVideoEncoderConfigurations")) {
            return wrapSoap(
                    "<trt:GetVideoEncoderConfigurationsResponse>" +
                            buildEncoderConfigXml("VEC_2", "Cam2_H264", width, height, fps, bitrateKbps) +
                            buildEncoderConfigXml("VEC_3", "Cam3_H264", width, height, fps, bitrateKbps) +
                    "</trt:GetVideoEncoderConfigurationsResponse>");
        }

        if (soapXml.contains("GetPresets")) {
            StringBuilder sb = new StringBuilder("<tptz:GetPresetsResponse>");
            org.json.JSONArray presets = mController.listPresets();
            for (int i = 0; i < presets.length(); i++) {
                org.json.JSONObject p = presets.optJSONObject(i);
                if (p == null) continue;
                String tok = p.optString("id", "preset_" + i);
                String nm = p.optString("name", tok).replace("&", "&amp;").replace("<", "&lt;");
                sb.append("<tptz:Preset token=\"").append(tok).append("\"><tt:Name>").append(nm).append("</tt:Name></tptz:Preset>");
            }
            sb.append("</tptz:GetPresetsResponse>");
            return wrapSoap(sb.toString());
        }
        if (soapXml.contains("GotoPreset")) {
            String tok = extractXmlValue(soapXml, "PresetToken");
            if (tok != null && !tok.isEmpty()) {
                mController.applyPreset(tok);
            }
            return wrapSoap("<tptz:GotoPresetResponse/>");
        }
        if (soapXml.contains("SetPreset")) {
            String nm = extractXmlValue(soapXml, "PresetName");
            String tok = extractXmlValue(soapXml, "PresetToken");
            org.json.JSONObject req = new org.json.JSONObject();
            try {
                if (tok != null) req.put("id", tok);
                if (nm != null) req.put("name", nm);
                req.put("captureCurrent", true);
            } catch (Exception ignored) {}
            org.json.JSONObject saved = mController.savePreset(req);
            String savedTok = saved.optString("id", "preset_1");
            return wrapSoap("<tptz:SetPresetResponse><tptz:PresetToken>" + savedTok + "</tptz:PresetToken></tptz:SetPresetResponse>");
        }

        // Respuesta genérica vacía válida para consultas opcionales
        return wrapSoap("<tds:GetCapabilitiesResponse/>");
    }

    private String buildGetSystemDateAndTime() {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        long ntpMs = mController.getNtpTimeMs();
        if (ntpMs > 0) {
            c.setTimeInMillis(ntpMs);
        }
        return "<tds:GetSystemDateAndTimeResponse><tds:SystemDateAndTime>" +
                "<tt:DateTimeType>NTP</tt:DateTimeType>" +
                "<tt:DaylightSavings>false</tt:DaylightSavings>" +
                "<tt:UTCDateTime>" +
                "<tt:Time><tt:Hour>" + c.get(Calendar.HOUR_OF_DAY) + "</tt:Hour>" +
                "<tt:Minute>" + c.get(Calendar.MINUTE) + "</tt:Minute>" +
                "<tt:Second>" + c.get(Calendar.SECOND) + "</tt:Second></tt:Time>" +
                "<tt:Date><tt:Year>" + c.get(Calendar.YEAR) + "</tt:Year>" +
                "<tt:Month>" + (c.get(Calendar.MONTH) + 1) + "</tt:Month>" +
                "<tt:Day>" + c.get(Calendar.DAY_OF_MONTH) + "</tt:Day></tt:Date>" +
                "</tt:UTCDateTime>" +
                "</tds:SystemDateAndTime></tds:GetSystemDateAndTimeResponse>";
    }

    private String buildVideoSourceXml(String token, int w, int h, int fps) {
        return "<trt:VideoSources token=\"" + token + "\">" +
                "<tt:Framerate>" + fps + "</tt:Framerate>" +
                "<tt:Resolution><tt:Width>" + w + "</tt:Width><tt:Height>" + h + "</tt:Height></tt:Resolution>" +
                "</trt:VideoSources>";
    }

    private String buildProfileXml(String token, String name, String vsToken, String vscToken, String vecToken,
                                   int w, int h, int fps, int bitrateKbps) {
        return "<trt:Profiles token=\"" + token + "\" fixed=\"true\">" +
                "<tt:Name>" + name + "</tt:Name>" +
                "<tt:VideoSourceConfiguration token=\"" + vscToken + "\">" +
                "<tt:Name>" + name + "_Src</tt:Name><tt:UseCount>1</tt:UseCount>" +
                "<tt:SourceToken>" + vsToken + "</tt:SourceToken>" +
                "<tt:Bounds x=\"0\" y=\"0\" width=\"" + w + "\" height=\"" + h + "\"/>" +
                "</tt:VideoSourceConfiguration>" +
                "<tt:VideoEncoderConfiguration token=\"" + vecToken + "\">" +
                "<tt:Name>" + name + "_H264</tt:Name><tt:UseCount>1</tt:UseCount>" +
                "<tt:Encoding>H264</tt:Encoding>" +
                "<tt:Resolution><tt:Width>" + w + "</tt:Width><tt:Height>" + h + "</tt:Height></tt:Resolution>" +
                "<tt:Quality>5</tt:Quality>" +
                "<tt:RateControl><tt:FrameRateLimit>" + fps + "</tt:FrameRateLimit>" +
                "<tt:EncodingInterval>1</tt:EncodingInterval><tt:BitrateLimit>" + bitrateKbps + "</tt:BitrateLimit></tt:RateControl>" +
                "<tt:H264><tt:GovLength>" + fps + "</tt:GovLength><tt:H264Profile>Baseline</tt:H264Profile></tt:H264>" +
                "<tt:SessionTimeout>PT60S</tt:SessionTimeout>" +
                "</tt:VideoEncoderConfiguration>" +
                "</trt:Profiles>";
    }

    private String buildEncoderConfigXml(String token, String name, int w, int h, int fps, int bitrateKbps) {
        return "<trt:Configurations token=\"" + token + "\">" +
                "<tt:Name>" + name + "</tt:Name><tt:UseCount>1</tt:UseCount>" +
                "<tt:Encoding>H264</tt:Encoding>" +
                "<tt:Resolution><tt:Width>" + w + "</tt:Width><tt:Height>" + h + "</tt:Height></tt:Resolution>" +
                "<tt:Quality>5</tt:Quality>" +
                "<tt:RateControl><tt:FrameRateLimit>" + fps + "</tt:FrameRateLimit>" +
                "<tt:EncodingInterval>1</tt:EncodingInterval><tt:BitrateLimit>" + bitrateKbps + "</tt:BitrateLimit></tt:RateControl>" +
                "<tt:H264><tt:GovLength>" + fps + "</tt:GovLength><tt:H264Profile>Baseline</tt:H264Profile></tt:H264>" +
                "<tt:SessionTimeout>PT60S</tt:SessionTimeout>" +
                "</trt:Configurations>";
    }

    private static String wrapSoap(String body) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<SOAP-ENV:Envelope xmlns:SOAP-ENV=\"http://www.w3.org/2003/05/soap-envelope\" " +
                "xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\" " +
                "xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" " +
                "xmlns:tptz=\"http://www.onvif.org/ver20/ptz/wsdl\" " +
                "xmlns:tt=\"http://www.onvif.org/ver10/schema\">\n" +
                "  <SOAP-ENV:Body>" + body + "</SOAP-ENV:Body>\n" +
                "</SOAP-ENV:Envelope>";
    }

    private static String extractXmlValue(String xml, String tag) {
        int start = xml.indexOf(tag + ">");
        if (start < 0) return null;
        int valStart = start + tag.length() + 1;
        int end = xml.indexOf('<', valStart);
        if (end < 0) return null;
        return xml.substring(valStart, end).trim();
    }
}
