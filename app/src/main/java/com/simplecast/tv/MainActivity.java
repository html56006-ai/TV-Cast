package com.simplecast.tv;

import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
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
    private static final int STREAM_CHUNK_BYTES = 262144;
    private static final long LOOP_CHECK_INTERVAL_MS = 8000L;

    private LinearLayout castStatusBar;
    private ImageView imgCastingThumb;
    private TextView tvCastingFile, tvCastingTarget;
    private Button btnStopCast;

    private String connectedTvName = null;
    private String connectedTvLocation = null;
    private Uri selectedMediaUri = null;
    private String selectedMediaType = null;
    private boolean isLoopEnabled = false;
    private volatile boolean userManuallyStopped = false;
    private volatile long streamSessionId = System.currentTimeMillis();

    private ServerSocket mediaServerSocket;
    private volatile boolean isServerRunning = false;
    private WifiManager.WifiLock highPerfWifiLock = null;
    private NsdManager nsdManager = null;
    private NsdManager.DiscoveryListener activeNsdListener = null;

    private final ExecutorService executorService = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Runnable loopMonitorRunnable = new Runnable() {
        @Override
        public void run() {
            if (isLoopEnabled && !userManuallyStopped && selectedMediaUri != null && connectedTvLocation != null) {
                checkAndReplayIfStopped();
            }
            mainHandler.postDelayed(this, LOOP_CHECK_INTERVAL_MS);
        }
    };

    private final ActivityResultLauncher<Intent> mediaPickerLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    Uri uri = result.getData().getData();
                    if (uri != null) {
                        try {
                            getContentResolver().takePersistableUriPermission(
                                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (Exception ignored) {
                        }
                        userManuallyStopped = false;
                        streamSessionId = System.currentTimeMillis();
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

        acquireHighPerfWifi();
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
            selectedMediaType = "gallery";
            imgCastingThumb.setImageResource(android.R.drawable.ic_menu_camera);
            openGalleryDirectly();
        });

        btnScreenMirroring.setOnClickListener(v -> {
            try {
                Intent intent = new Intent(Settings.ACTION_CAST_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Exception ignored) {
            }
        });

        castStatusBar.setOnClickListener(v -> {
            if (selectedMediaUri != null) {
                openMediaControlsDialog();
            }
        });

        btnStopCast.setOnClickListener(v -> {
            userManuallyStopped = true;
            stopPlaybackOnTv();
            SmartVideoStreamEngine.clearCache();
            selectedMediaUri = null;
            castStatusBar.setVisibility(View.GONE);
            Toast.makeText(this, "Casting stopped", Toast.LENGTH_SHORT).show();
        });

        mainHandler.postDelayed(loopMonitorRunnable, LOOP_CHECK_INTERVAL_MS);
    }

    private void acquireHighPerfWifi() {
        try {
            WifiManager wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifiManager != null && highPerfWifiLock == null) {
                highPerfWifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "cast_wifi_lock");
                highPerfWifiLock.setReferenceCounted(false);
                if (!highPerfWifiLock.isHeld()) {
                    highPerfWifiLock.acquire();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseHighPerfWifi() {
        try {
            if (highPerfWifiLock != null && highPerfWifiLock.isHeld()) {
                highPerfWifiLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        acquireHighPerfWifi();
        startMediaEngine();
        if (selectedMediaUri != null && !userManuallyStopped && castStatusBar != null) {
            castStatusBar.setVisibility(View.VISIBLE);
        }
    }

    private String inspectVideoResolution(Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(this, uri);
            String wStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            if (wStr != null && hStr != null) {
                int w = Integer.parseInt(wStr);
                int h = Integer.parseInt(hStr);
                if (w > 0 && h > 0) {
                    return w + "x" + h;
                }
            }
        } catch (Exception ignored) {
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private void checkAndReplayIfStopped() {
        if (selectedMediaUri == null || connectedTvLocation == null || userManuallyStopped) return;
        executorService.execute(() -> {
            try {
                String controlUrl = findAvTransportControlUrl(connectedTvLocation);
                if (controlUrl == null) return;
                String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                        "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                        "<s:Body>" +
                        "<u:GetTransportInfo xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                        "<InstanceID>0</InstanceID>" +
                        "</u:GetTransportInfo>" +
                        "</s:Body>" +
                        "</s:Envelope>";
                String responseXml = sendSoapRequestWithBody(controlUrl,
                        "\"urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo\"",
                        body);
                if (responseXml != null && responseXml.contains("STOPPED")) {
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
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void openMediaControlsDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        View dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_cast_to, null);
        builder.setView(dialogView);

        AlertDialog dialog = builder.create();
        TextView tvTitle = dialogView.findViewById(R.id.tvAvailableTitle);
        ProgressBar progress = dialogView.findViewById(R.id.progressSearching);
        ListView listView = dialogView.findViewById(R.id.listTvDevices);
        ImageButton btnRefresh = dialogView.findViewById(R.id.btnRefreshDevices);
        Button btnClose = dialogView.findViewById(R.id.btnCancelCastDialog);

        progress.setVisibility(View.GONE);
        btnRefresh.setVisibility(View.GONE);
        tvTitle.setText("Media Controls (" + getFileNameFromUri(selectedMediaUri) + ")");

        List<String> actions = new ArrayList<>();
        actions.add("Replay / Play on TV");
        actions.add("Pause on TV");
        actions.add("Loop Video: " + (isLoopEnabled ? "ON (Tap to turn OFF)" : "OFF (Tap to turn ON)"));
        actions.add("Inspect Photo (Zoom / Pan)");

        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, actions) {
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
        listView.setAdapter(adapter);

        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position == 0) {
                if (selectedMediaUri != null) {
                    userManuallyStopped = false;
                    castSelectedMediaToTv(selectedMediaUri, getFileNameFromUri(selectedMediaUri));
                }
                dialog.dismiss();
            } else if (position == 1) {
                sendTransportAction("Pause");
                Toast.makeText(this, "Pause sent to TV", Toast.LENGTH_SHORT).show();
                dialog.dismiss();
            } else if (position == 2) {
                isLoopEnabled = !isLoopEnabled;
                actions.set(2, "Loop Video: " + (isLoopEnabled ? "ON (Tap to turn OFF)" : "OFF (Tap to turn ON)"));
                adapter.notifyDataSetChanged();
                Toast.makeText(this, "Loop " + (isLoopEnabled ? "Enabled" : "Disabled"), Toast.LENGTH_SHORT).show();
            } else if (position == 3) {
                dialog.dismiss();
                openPhotoZoomDialog();
            }
        });

        btnClose.setText("CLOSE");
        btnClose.setOnClickListener(v -> dialog.dismiss());
        dialog.show();
    }

    private void openPhotoZoomDialog() {
        if (selectedMediaUri == null) return;
        try (InputStream is = getContentResolver().openInputStream(selectedMediaUri)) {
            if (is == null) return;
            Bitmap bitmap = BitmapFactory.decodeStream(is);
            if (bitmap == null) {
                Toast.makeText(this, "Zoom preview works on image files", Toast.LENGTH_SHORT).show();
                return;
            }

            AlertDialog.Builder builder = new AlertDialog.Builder(this);
            LinearLayout container = new LinearLayout(this);
            container
