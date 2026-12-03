package com.simplecast.tv;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CastTransportEngine {

    public interface TransportCallback {
        void onComplete(boolean launched, String statusText);
    }

    public static void tryEnhancedCast(
            String locationUrl,
            String streamUrl,
            String mimeType,
            String title,
            TransportCallback callback
    ) {
        if (locationUrl != null && locationUrl.startsWith("http")) {
            String controlUrl = findControlUrl(locationUrl);
            if (controlUrl != null) {
                String safeUrl = escapeXml(streamUrl);
                String safeTitle = escapeXml(title != null ? title : "Ultra HD Media");
                String safeMime = escapeXml(mimeType != null ? mimeType : "video/mp4");

                String[] protocolVariants = new String[]{
                        "http-get:*:" + safeMime + ":DLNA.ORG_PN=AVC_MP4_HP_HD_1080i_60_T;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000",
                        "http-get:*:" + safeMime + ":DLNA.ORG_PN=AVC_MP4_MP_HD_1080i_60_T;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000",
                        "http-get:*:" + safeMime + ":DLNA.ORG_PN=MPEG_TS_SD_EU_ISO;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000",
                        "http-get:*:" + safeMime + ":DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000",
                        "http-get:*:video/*:*",
                        "http-get:*:*:*"
                };

                for (String proto : protocolVariants) {
                    try {
                        String metadata = "&lt;DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                                "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"&gt;" +
                                "&lt;item id=\"0\" parentID=\"-1\" restricted=\"1\"&gt;" +
                                "&lt;dc:title&gt;" + safeTitle + "&lt;/dc:title&gt;" +
                                "&lt;upnp:class&gt;object.item.videoItem&lt;/upnp:class&gt;" +
                                "&lt;res protocolInfo=\"" + escapeXml(proto) + "\"&gt;" + safeUrl + "&lt;/res&gt;" +
                                "&lt;/item&gt;&lt;/DIDL-Lite&gt;";

                        String setUri = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                                "<s:Body>" +
                                "<u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                                "<InstanceID>0</InstanceID>" +
                                "<CurrentURI>" + safeUrl + "</CurrentURI>" +
                                "<CurrentURIMetaData>" + metadata + "</CurrentURIMetaData>" +
                                "</u:SetAVTransportURI>" +
                                "</s:Body>" +
                                "</s:Envelope>";

                        int code = postSoap(controlUrl,
                                "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"",
                                setUri);

                        if (code == 200) {
                            String play = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                                    "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                                    "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                                    "<s:Body>" +
                                    "<u:Play xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                                    "<InstanceID>0</InstanceID>" +
                                    "<Speed>1</Speed>" +
                                    "</u:Play>" +
                                    "</s:Body>" +
                                    "</s:Envelope>";
                            int playCode = postSoap(controlUrl,
                                    "\"urn:schemas-upnp-org:service:AVTransport:1#Play\"",
                                    play);
                            if (playCode == 200) {
                                callback.onComplete(true, "DLNA Heavy Frame Engine");
                                return;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        AlternativeStreamHelper.pushFallbackStream(locationUrl, streamUrl, title, (ok, msg) -> {
            callback.onComplete(ok, ok ? "DLNA Heavy Stream" : "DLNA Ready");
        });
    }

    private static String findControlUrl(String locationUrl) {
        try {
            URL base = new URL(locationUrl);
            BufferedReader reader = new BufferedReader(new InputStreamReader(base.openStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();

            String xml = sb.toString();
            Pattern p = Pattern.compile("(?is)<service>.*?AVTransport.*?</service>");
            Matcher m = p.matcher(xml);
            if (m.find()) {
                String block = m.group();
                int s = block.indexOf("<controlURL>");
                int e = block.indexOf("</controlURL>");
                if (s != -1 && e != -1 && e > s) {
                    String raw = block.substring(s + "<controlURL>".length(), e).trim();
                    return new URL(base, raw).toString();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static int postSoap(String controlUrl, String soapAction, String body) throws Exception {
        URL url = new URL(controlUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(12000);
        conn.setReadTimeout(12000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
        conn.setRequestProperty("SOAPACTION", soapAction);

        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(out);
        }
        int code = conn.getResponseCode();
        conn.disconnect();
        return code;
    }

    private static String escapeXml(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
