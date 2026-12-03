package com.simplecast.tv;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AlternativeStreamHelper {

    public interface StreamCallback {
        void onResult(boolean success, String message);
    }

    public static String resolveControlUrl(String locationUrl) {
        if (locationUrl == null || !locationUrl.startsWith("http")) return null;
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
            Pattern pattern = Pattern.compile("(?is)<service>.*?AVTransport.*?</service>");
            Matcher matcher = pattern.matcher(xml);
            if (matcher.find()) {
                String block = matcher.group();
                int start = block.indexOf("<controlURL>");
                int end = block.indexOf("</controlURL>");
                if (start != -1 && end != -1 && end > start) {
                    String raw = block.substring(start + "<controlURL>".length(), end).trim();
                    return new URL(base, raw).toString();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static void pushFallbackStream(String locationUrl, String streamUrl, String title, StreamCallback callback) {
        try {
            String controlUrl = resolveControlUrl(locationUrl);
            if (controlUrl == null) {
                callback.onResult(false, "Fallback transport not available");
                return;
            }

            String safeUrl = escapeXml(streamUrl);
            String safeTitle = escapeXml(title != null ? title : "Heavy Media");
            String metadata = "&lt;DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                    "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                    "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"&gt;" +
                    "&lt;item id=\"0\" parentID=\"-1\" restricted=\"1\"&gt;" +
                    "&lt;dc:title&gt;" + safeTitle + "&lt;/dc:title&gt;" +
                    "&lt;res protocolInfo=\"http-get:*:*:*\"&gt;" + safeUrl + "&lt;/res&gt;" +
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
                postSoap(controlUrl,
                        "\"urn:schemas-upnp-org:service:AVTransport:1#Play\"",
                        play);
                callback.onResult(true, "Alternative stream active");
            } else {
                callback.onResult(false, "TV rejected stream (HTTP " + code + ")");
            }
        } catch (Exception e) {
            callback.onResult(false, "Fallback error");
        }
    }

    private static int postSoap(String controlUrl, String soapAction, String body) throws Exception {
        URL url = new URL(controlUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(4500);
        conn.setReadTimeout(4500);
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
