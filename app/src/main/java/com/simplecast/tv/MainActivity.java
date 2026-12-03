package com.simplecast.tv;

import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends AppCompatActivity {

    private static final int MEDIA_PORT = 8080;

    private LinearLayout castStatusBar;
    private ImageView imgCastingThumb;
    private TextView tvCastingFile, tvCastingTarget;
    private Button btnStopCast;

    private String connectedTvName = null;
    private String connectedTvLocation = null;
    private Uri selectedMediaUri = null;
    private String selectedMediaType = null;

    private ServerSocket mediaServerSocket;
    private volatile boolean isServerRunning = false;

    private final ExecutorService executorService = Executors.newCachedThreadPool();

    private final ActivityResultLauncher<Intent> mediaPickerLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    Uri uri = result.getData().getData();
                    if (uri != null) {
                        selectedMediaUri = uri;
                        String fileName = getFileNameFromUri(uri);
                        showCastingBar(fileName);

                        if (connectedTvName != null) {
                            castSelectedMediaToTv(uri, fileName);
                        } else {
                            Toast.makeText(this, "Selected: " + fileName + " — Tap Cast to pick TV", Toast.LENGTH_SHORT).show();
                        }
                    }
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        startMediaEngine();

        ImageButton btnCastTop = findViewById(R.id.btnCastTop);
        LinearLayout btnVideo = findViewById(R.id.btnVideo);
        LinearLayout btnPhoto = findViewById(R.id.btnPhoto);
        LinearLayout btnAudio = findViewById(R.id.btnAudio);
        LinearLayout btnGallery = findViewById(R.id.btnGallery);
        LinearLayout btnScreenMirroring = findViewById(R.id.btnScreenMirroring);

        castStatusBar = findViewById(R.id.castStatusBar);
        imgCastingThumb = findViewById(R.id.imgCastingThumb);
        tvCastingFile = findViewById(R.id.tvCastingFile);
        tvCastingTarget = findViewById(R.id.tvCastingTarget);
        btnStopCast = findViewById(R.id.btnStopCast);

        btnCastTop.setOnClickListener(v -> openCastToDialog());

        btnVideo.setOnClickListener(v -> {
            selectedMediaType = "video/*";
            imgCastingThumb.setImageResource(android.R.drawable.ic_media_play);
            pickMedia("video/*");
        });

        btnPhoto.setOnClickListener(v -> {
            selectedMediaType = "image/*";
            imgCastingThumb.setImageResource(android.R.drawable.ic_menu_gallery);
            pickMedia("image/*");
        });

        btnAudio.setOnClickListener(v -> {
            selectedMediaType = "audio/*";
            imgCastingThumb.setImageResource(android.R.drawable.ic_lock_silent_mode_off);
            pickMedia("audio/*");
        });

        btnGallery.setOnClickListener(v -> {
            selectedMediaType = "image/* video/*";
            imgCastingThumb.setImageResource(android.R.drawable.ic_menu_camera);
            openGalleryDirectly();
        });

        btnScreenMirroring.setOnClickListener(v -> {
            try {
                Intent intent = new Intent(Settings.ACTION_CAST_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Exception e) {
                openCastToDialog();
            }
        });

        btnStopCast.setOnClickListener(v -> {
            selectedMediaUri = null;
            castStatusBar.setVisibility(View.GONE);
            Toast.makeText(this, "Casting stopped", Toast.LENGTH_SHORT).show();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (selectedMediaUri != null && castStatusBar != null) {
            castStatusBar.setVisibility(View.VISIBLE);
        }
    }

    private void startMediaEngine() {
        if (isServerRunning) return;
        isServerRunning = true;
        executorService.execute(() -> {
            try {
                mediaServerSocket = new ServerSocket(MEDIA_PORT);
                while (isServerRunning && !mediaServerSocket.isClosed()) {
                    Socket client = mediaServerSocket.accept();
                    executorService.execute(() -> serveMediaSocket(client));
                }
            } catch (Exception ignored) {
            }
        });
    }

    private long getMediaLength(Uri uri) {
        try (AssetFileDescriptor afd = getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (afd != null && afd.getLength() > 0) {
                return afd.getLength();
            }
        } catch (Exception ignored) {
        }
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (idx != -1 && !cursor.isNull(idx)) {
                    return cursor.getLong(idx);
                }
            }
        } catch (Exception ignored) {
        }
        return -1L;
    }

    private void serveMediaSocket(Socket client) {
        try (Socket socket = client;
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
             OutputStream rawOut = socket.getOutputStream();
             BufferedOutputStream out = new BufferedOutputStream(rawOut)) {

            String requestLine = in.readLine();
            if (requestLine == null) return;
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                // Consume headers
            }

            if (selectedMediaUri == null) {
                String notFound = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(notFound.getBytes(StandardCharsets.UTF_8));
                out.flush();
                return;
            }

            ContentResolver resolver = getContentResolver();
            String mimeType = resolver.getType(selectedMediaUri);
            if (mimeType == null) {
                if ("video/*".equals(selectedMediaType)) mimeType = "video/mp4";
                else if ("image/*".equals(selectedMediaType)) mimeType = "image/jpeg";
                else if ("audio/*".equals(selectedMediaType)) mimeType = "audio/mpeg";
                else mimeType = "application/octet-stream";
            }

            long contentLength = getMediaLength(selectedMediaUri);
            StringBuilder headers = new StringBuilder();
            headers.append("HTTP/1.1 200 OK\r\n");
            headers.append("Content-Type: ").append(mimeType).append("\r\n");
            headers.append("Accept-Ranges: bytes\r\n");
            if (contentLength > 0) {
                headers.append("Content-Length: ").append(contentLength).append("\r\n");
            }
            headers.append("Connection: close\r\n\r\n");
            out.write(headers.toString().getBytes(StandardCharsets.UTF_8));

            try (InputStream stream = resolver.openInputStream(selectedMediaUri)) {
                if (stream != null) {
                    byte[] buffer = new byte[32768];
                    int read;
                    while ((read = stream.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                    out.flush();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private String getDeviceLocalIp() {
        try {
            WifiManager wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifiManager != null) {
                WifiInfo info = wifiManager.getConnectionInfo();
                int ip = info.getIpAddress();
                if (ip != 0) {
                    return String.format(Locale.US, "%d.%d.%d.%d",
                            (ip & 0xff),
                            (ip >> 8 & 0xff),
                            (ip >> 16 & 0xff),
                            (ip >> 24 & 0xff));
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void pickMedia(String mimeType) {
        Intent docIntent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        docIntent.addCategory(Intent.CATEGORY_OPENABLE);
        docIntent.setType(mimeType);
        try {
            mediaPickerLauncher.launch(docIntent);
        } catch (Exception e) {
            Intent contentIntent = new Intent(Intent.ACTION_GET_CONTENT);
            contentIntent.addCategory(Intent.CATEGORY_OPENABLE);
            contentIntent.setType(mimeType);
            try {
                mediaPickerLauncher.launch(contentIntent);
            } catch (Exception ex) {
                Toast.makeText(this, "Unable to open media picker", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void openGalleryDirectly() {
        Intent contentIntent = new Intent(Intent.ACTION_GET_CONTENT);
        contentIntent.addCategory(Intent.CATEGORY_OPENABLE);
        contentIntent.setType("*/*");
        contentIntent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
        try {
            mediaPickerLauncher.launch(contentIntent);
        } catch (Exception e) {
            pickMedia("*/*");
        }
    }

    private void showCastingBar(String fileName) {
        castStatusBar.setVisibility(View.VISIBLE);
        tvCastingFile.setText(fileName);
        if (connectedTvName != null) {
            tvCastingTarget.setText(connectedTvName + " • Connected");
        } else {
            tvCastingTarget.setText("Select TV to cast");
        }
    }

    private void openCastToDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        View dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_cast_to, null);
        builder.setView(dialogView);

        AlertDialog dialog = builder.create();

        ProgressBar progressSearching = dialogView.findViewById(R.id.progressSearching);
        TextView tvAvailableTitle = dialogView.findViewById(R.id.tvAvailableTitle);
        ListView listTvDevices = dialogView.findViewById(R.id.listTvDevices);
        ImageButton btnRefreshDevices = dialogView.findViewById(R.id.btnRefreshDevices);
        Button btnCancelCastDialog = dialogView.findViewById(R.id.btnCancelCastDialog);

        List<String> displayDevices = new ArrayList<>();
        List<String> deviceLocations = new ArrayList<>();
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, displayDevices) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View row = super.getView(position, convertView, parent);
                TextView textView = row.findViewById(android.R.id.text1);
                if (textView != null) {
                    textView.setTextColor(0xFFF1F5F9);
                    textView.setTextSize(14f);
                }
                return row;
            }
        };
        listTvDevices.setAdapter(adapter);

        Runnable startScan = () -> {
            displayDevices.clear();
            deviceLocations.clear();
            adapter.notifyDataSetChanged();
            progressSearching.setVisibility(View.VISIBLE);
            tvAvailableTitle.setText("Searching TV devices...");

            discoverDlnaDevices(foundLabels -> runOnUiThread(() -> {
                progressSearching.setVisibility(View.GONE);
                for (String item : foundLabels) {
                    String[] parts = item.split("\\|\\|", 2);
                    displayDevices.add(parts[0]);
                    deviceLocations.add(parts.length > 1 ? parts[1] : "");
                }
                tvAvailableTitle.setText("Available TVs (" + displayDevices.size() + ")");
                adapter.notifyDataSetChanged();
            }));
        };

        btnRefreshDevices.setOnClickListener(v -> startScan.run());
        btnCancelCastDialog.setOnClickListener(v -> dialog.dismiss());

        listTvDevices.setOnItemClickListener((parent, view, position, id) -> {
            connectedTvName = displayDevices.get(position);
            connectedTvLocation = deviceLocations.get(position);

            if (castStatusBar.getVisibility() == View.VISIBLE) {
                tvCastingTarget.setText(connectedTvName + " • Connected");
            }
            Toast.makeText(this, "Connected to " + connectedTvName, Toast.LENGTH_SHORT).show();
            dialog.dismiss();

            if (selectedMediaUri != null) {
                castSelectedMediaToTv(selectedMediaUri, getFileNameFromUri(selectedMediaUri));
            }
        });

        dialog.show();
        startScan.run();
    }

    private void castSelectedMediaToTv(Uri uri, String fileName) {
        if (connectedTvLocation == null || !connectedTvLocation.startsWith("http")) {
            runOnUiThread(() -> {
                castStatusBar.setVisibility(View.VISIBLE);
                Toast.makeText(this, "Connected to " + connectedTvName, Toast.LENGTH_SHORT).show();
            });
            return;
        }

        executorService.execute(() -> {
            try {
                startMediaEngine();
                String ip = getDeviceLocalIp();
                if (ip == null) {
                    runOnUiThread(() -> {
                        castStatusBar.setVisibility(View.VISIBLE);
                        Toast.makeText(this, "Please connect phone and TV to the same Wi-Fi", Toast.LENGTH_SHORT).show();
                    });
                    return;
                }

                String controlUrl = findAvTransportControlUrl(connectedTvLocation);
                if (controlUrl == null) {
                    runOnUiThread(() -> {
                        castStatusBar.setVisibility(View.VISIBLE);
                        Toast.makeText(this, "Connected to " + connectedTvName + " (ready)", Toast.LENGTH_SHORT).show();
                    });
                    return;
                }

                String internalSource = "http://" + ip + ":" + MEDIA_PORT + "/cast";
                String setUriBody = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                        "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                        "<s:Body>" +
                        "<u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                        "<InstanceID>0</InstanceID>" +
                        "<CurrentURI>" + escapeXml(internalSource) + "</CurrentURI>" +
                        "<CurrentURIMetaData></CurrentURIMetaData>" +
                        "</u:SetAVTransportURI>" +
                        "</s:Body>" +
                        "</s:Envelope>";

                int status = sendSoapRequest(controlUrl,
                        "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"",
                        setUriBody);

                if (status == 200) {
                    String playBody = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                            "<s:Body>" +
                            "<u:Play xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                            "<InstanceID>0</InstanceID>" +
                            "<Speed>1</Speed>" +
                            "</u:Play>" +
                            "</s:Body>" +
                            "</s:Envelope>";
                    sendSoapRequest(controlUrl,
                            "\"urn:schemas-upnp-org:service:AVTransport:1#Play\"",
                            playBody);

                    runOnUiThread(() -> {
                        castStatusBar.setVisibility(View.VISIBLE);
                        tvCastingTarget.setText(connectedTvName + " • Casting");
                        Toast.makeText(this, "Casting " + fileName + " to " + connectedTvName, Toast.LENGTH_SHORT).show();
                    });
                } else {
                    runOnUiThread(() -> {
                        castStatusBar.setVisibility(View.VISIBLE);
                        tvCastingTarget.setText(connectedTvName + " • Hold");
                        Toast.makeText(this, "TV format not supported — select another file or tap STOP", Toast.LENGTH_SHORT).show();
                    });
                }
            } catch (Exception e) {
                runOnUiThread(() -> {
                    castStatusBar.setVisibility(View.VISIBLE);
                    Toast.makeText(this, "Signal held — ready for next media", Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    private String findAvTransportControlUrl(String locationUrl) {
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
            Pattern servicePattern = Pattern.compile("(?is)<service>.*?AVTransport.*?</service>");
            Matcher matcher = servicePattern.matcher(xml);
            if (matcher.find()) {
                String serviceBlock = matcher.group();
                int start = serviceBlock.indexOf("<controlURL>");
                int end = serviceBlock.indexOf("</controlURL>");
                if (start != -1 && end != -1 && end > start) {
                    String rawControl = serviceBlock.substring(start + "<controlURL>".length(), end).trim();
                    return new URL(base, rawControl).toString();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private int sendSoapRequest(String controlUrl, String soapAction, String body) throws Exception {
        URL url = new URL(controlUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(4000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
        conn.setRequestProperty("SOAPACTION", soapAction);

        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }
        int code = conn.getResponseCode();
        conn.disconnect();
        return code;
    }

    private String escapeXml(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private interface ScanCallback {
        void onScanComplete(List<String> results);
    }

    private void discoverDlnaDevices(ScanCallback callback) {
        executorService.execute(() -> {
            Set<String> uniqueEntries = new HashSet<>();
            WifiManager.MulticastLock multicastLock = null;
            DatagramSocket socket = null;

            try {
                WifiManager wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wifiManager != null) {
                    multicastLock = wifiManager.createMulticastLock("dlna_lock");
                    multicastLock.setReferenceCounted(true);
                    multicastLock.acquire();
                }

                String ssdpQuery = "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 2\r\n" +
                        "ST: upnp:rootdevice\r\n\r\n";

                InetAddress group = InetAddress.getByName("239.255.255.250");
                socket = new DatagramSocket();
                socket.setSoTimeout(2500);

                byte[] sendData = ssdpQuery.getBytes();
                DatagramPacket sendPacket = new DatagramPacket(sendData, sendData.length, group, 1900);
                socket.send(sendPacket);

                long startTime = System.currentTimeMillis();
                while (System.currentTimeMillis() - startTime < 2600) {
                    try {
                        byte[] buf = new byte[2048];
                        DatagramPacket receivePacket = new DatagramPacket(buf, buf.length);
                        socket.receive(receivePacket);

                        String response = new String(receivePacket.getData(), 0, receivePacket.getLength());
                        String location = extractHeader(response, "LOCATION");
                        String friendlyName = fetchFriendlyName(location);

                        if (friendlyName == null || friendlyName.trim().isEmpty()) {
                            friendlyName = receivePacket.getAddress().getHostAddress();
                        }

                        uniqueEntries.add(friendlyName.trim() + "\nDLNA||" + (location != null ? location : ""));
                    } catch (SocketTimeoutException ignored) {
                        break;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (socket != null && !socket.isClosed()) {
                    socket.close();
                }
                if (multicastLock != null && multicastLock.isHeld()) {
                    multicastLock.release();
                }
            }

            callback.onScanComplete(new ArrayList<>(uniqueEntries));
        });
    }

    private String extractHeader(String response, String headerName) {
        String[] lines = response.split("\r\n");
        for (String line : lines) {
            if (line.toLowerCase().startsWith(headerName.toLowerCase() + ":")) {
                return line.substring(headerName.length() + 1).trim();
            }
        }
        return null;
    }

    private String fetchFriendlyName(String locationUrl) {
        if (locationUrl == null || !locationUrl.startsWith("http")) return null;
        try {
            URL url = new URL(locationUrl);
            BufferedReader reader = new BufferedReader(new InputStreamReader(url.openStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();

            String xml = sb.toString();
            int start = xml.indexOf("<friendlyName>");
            int end = xml.indexOf("</friendlyName>");
            if (start != -1 && end != -1 && end > start) {
                return xml.substring(start + "<friendlyName>".length(), end).trim();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String getFileNameFromUri(Uri uri) {
        String result = null;
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int displayIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (displayIdx != -1) {
                        result = cursor.getString(displayIdx);
                    } else {
                        int mediaIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME);
                        if (mediaIdx != -1) {
                            result = cursor.getString(mediaIdx);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (result == null) {
            result = uri.getLastPathSegment();
        }
        return result != null ? result : "Selected File";
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        isServerRunning = false;
        try {
            if (mediaServerSocket != null && !mediaServerSocket.isClosed()) {
                mediaServerSocket.close();
            }
        } catch (Exception ignored) {
        }
        executorService.shutdownNow();
    }
}
