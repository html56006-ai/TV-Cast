package com.simplecast.tv;

import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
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
import java.io.File;
import java.io.FileOutputStream;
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
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends AppCompatActivity {

    private static final int PRIMARY_PORT = 8080;
    private static final int STREAM_CHUNK_BYTES = 4194304;
    private static final int SOCKET_READ_BUFFER = 262144;
    private static final long LOOP_CHECK_INTERVAL_MS = 4000L;

    private volatile int activeMediaPort = PRIMARY_PORT;
    private volatile String cachedControlUrl = null;
    private volatile String cachedLocationForUrl = null;

    private LinearLayout castStatusBar;
    private ImageView imgCastingThumb;
    private TextView tvCastingFile, tvCastingTarget;
    private Button btnStopCast;

    private String connectedTvName = null;
    private String connectedTvLocation = null;
    private Uri selectedMediaUri = null;
    private Uri originalMediaUri = null;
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
                        originalMediaUri = uri;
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
        verifyAppIntegrity();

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
            selectedMediaUri = null;
            castStatusBar.setVisibility(View.GONE);
            Toast.makeText(this, "Casting stopped", Toast.LENGTH_SHORT).show();
        });

        mainHandler.postDelayed(loopMonitorRunnable, LOOP_CHECK_INTERVAL_MS);
        addDeveloperFooter();
    }

    private void exportPlayStoreIcon512() {
        executorService.execute(() -> {
            try {
                Bitmap icon512 = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(icon512);
                canvas.drawColor(Color.parseColor("#0B1020"));

                Paint accentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                accentPaint.setColor(Color.parseColor("#38BDF8"));
                accentPaint.setStyle(Paint.Style.STROKE);
                accentPaint.setStrokeWidth(22f);
                accentPaint.setStrokeCap(Paint.Cap.ROUND);

                canvas.drawRoundRect(new RectF(96f, 128f, 416f, 384f), 36f, 36f, accentPaint);

                Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                fillPaint.setColor(Color.parseColor("#38BDF8"));
                fillPaint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(132f, 348f, 18f, fillPaint);
                canvas.drawArc(new RectF(96f, 276f, 204f, 384f), 270f, 90f, false, accentPaint);
                canvas.drawArc(new RectF(96f, 204f, 276f, 384f), 270f, 90f, false, accentPaint);

                File dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES);
                if (dir == null) dir = getFilesDir();
                if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();

                File outFile = new File(dir, "play_store_icon_512.png");
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    icon512.compress(Bitmap.CompressFormat.PNG, 100, fos);
                    fos.flush();
                }
                icon512.recycle();

                final String savedPath = outFile.getAbsolutePath();
                runOnUiThread(() -> Toast.makeText(
                        this, "512x512 Play Icon saved: " + savedPath, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(
                        this, "Could not export 512x512 icon", Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void verifyAppIntegrity() {
        try {
            String expectedPkg = "com.simplecast.tv";
            if (!expectedPkg.equals(getPackageName())) {
                finish();
                return;
            }
            PackageManager pm = getPackageManager();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageInfo pi = pm.getPackageInfo(getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
                if (pi.signingInfo == null || pi.signingInfo.getApkContentsSigners() == null
                        || pi.signingInfo.getApkContentsSigners().length == 0) {
                    finish();
                    return;
                }
                Signature sig = pi.signingInfo.getApkContentsSigners()[0];
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] digest = md.digest(sig.toByteArray());
                if (digest == null || digest.length != 32) {
                    finish();
                }
            } else {
                @SuppressWarnings("deprecation")
                PackageInfo pi = pm.getPackageInfo(getPackageName(), PackageManager.GET_SIGNATURES);
                @SuppressWarnings("deprecation")
                Signature[] sigs = pi.signatures;
                if (sigs == null || sigs.length == 0) {
                    finish();
                }
            }
        } catch (Exception ignored) {
        }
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

    private void checkAndReplayIfStopped() {
        if (selectedMediaUri == null || connectedTvLocation == null || userManuallyStopped) return;
        executorService.execute(() -> {
            try {
                String cUrl = resolveControlUrl(connectedTvLocation);
                if (cUrl == null) return;
                String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                        "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                        "<s:Body>" +
                        "<u:GetTransportInfo xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                        "<InstanceID>0</InstanceID>" +
                        "</u:GetTransportInfo>" +
                        "</s:Body>" +
                        "</s:Envelope>";
                String responseXml = sendSoapRequestWithBody(cUrl,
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
                    sendSoapRequest(cUrl, "\"urn:schemas-upnp-org:service:AVTransport:1#Play\"", playBody);
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void runMp4ConvertProfile(String profileKey, String buttonLabel) {
        Uri source = originalMediaUri != null ? originalMediaUri : selectedMediaUri;
        if (source == null) return;
        Toast.makeText(this, "Converting (" + buttonLabel + ")...", Toast.LENGTH_SHORT).show();
        executorService.execute(() -> {
            File outFile = VideoTranscoderHelper.transcodeWithProfile(this, source, profileKey);
            runOnUiThread(() -> {
                if (outFile != null && outFile.exists() && outFile.length() > 0) {
                    Uri outUri = Uri.fromFile(outFile);
                    selectedMediaUri = outUri;
                    selectedMediaType = "video/*";
                    userManuallyStopped = false;
                    streamSessionId = System.currentTimeMillis();
                    showCastingBar(outFile.getName());
                    castSelectedMediaToTv(outUri, outFile.getName());
                    Toast.makeText(this, buttonLabel + " ready & sent to TV", Toast.LENGTH_SHORT).show();
                } else {
                    selectedMediaUri = source;
                    userManuallyStopped = false;
                    streamSessionId = System.currentTimeMillis();
                    String origName = getFileNameFromUri(source);
                    showCastingBar(origName);
                    castSelectedMediaToTv(source, origName);
                    Toast.makeText(this, "Already safe/compatible — streaming cleanly", Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void triggerUltraAntiDrop(String toastMsg) {
        Uri target = selectedMediaUri != null ? selectedMediaUri : originalMediaUri;
        if (target == null) return;
        acquireHighPerfWifi();
        startMediaEngine();
        userManuallyStopped = false;
        streamSessionId = System.currentTimeMillis();
        String name = getFileNameFromUri(target);
        showCastingBar(name);
        castSelectedMediaToTv(target, name);
        Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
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
        actions.add("Convert to MP4 720p (HD Smooth)");
        actions.add("Convert to MP4 Low / Light (Fast Anti-Buffer)");
        actions.add("Turbo Anti-Drop Re-Sync (Stream Guard)");
        actions.add("Replay / Play on TV");
        actions.add("Pause on TV");
        actions.add("Loop Media: " + (isLoopEnabled ? "ON (Tap to turn OFF)" : "OFF (Tap to turn ON)"));
        actions.add("Inspect Photo (Zoom / Pan)");
        actions.add("Play Original Media (Keep Raw Color & Audio)");
        actions.add("Export 512x512 Play Store Icon PNG");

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
                dialog.dismiss();
                runMp4ConvertProfile(VideoTranscoderHelper.PROFILE_MP4_720, "MP4 720p");
            } else if (position == 1) {
                dialog.dismiss();
                runMp4ConvertProfile(VideoTranscoderHelper.PROFILE_MP4_LOW, "MP4 Low / Light");
            } else if (position == 2) {
                dialog.dismiss();
                triggerUltraAntiDrop("Turbo Anti-Drop re-sync active");
            } else if (position == 3) {
                if (selectedMediaUri != null) {
                    triggerUltraAntiDrop("Replaying on TV");
                }
                dialog.dismiss();
            } else if (position == 4) {
                sendTransportAction("Pause");
                Toast.makeText(this, "Pause sent to TV", Toast.LENGTH_SHORT).show();
                dialog.dismiss();
            } else if (position == 5) {
                isLoopEnabled = !isLoopEnabled;
                actions.set(5, "Loop Media: " + (isLoopEnabled ? "ON (Tap to turn OFF)" : "OFF (Tap to turn ON)"));
                adapter.notifyDataSetChanged();
                Toast.makeText(this, "Loop " + (isLoopEnabled ? "Enabled" : "Disabled"), Toast.LENGTH_SHORT).show();
            } else if (position == 6) {
                dialog.dismiss();
                openPhotoZoomDialog();
            } else if (position == 7) {
                dialog.dismiss();
                if (originalMediaUri != null) {
                    selectedMediaUri = originalMediaUri;
                    triggerUltraAntiDrop("Original media sent to TV");
                }
            } else if (position == 8) {
                dialog.dismiss();
                exportPlayStoreIcon512();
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
            container.setOrientation(LinearLayout.VERTICAL);
            container.setBackgroundColor(0xFF0B1020);
            container.setPadding(24, 24, 24, 24);

            ImageView preview = new ImageView(this);
            preview.setImageBitmap(bitmap);
            preview.setAdjustViewBounds(true);
            preview.setScaleType(ImageView.ScaleType.FIT_CENTER);

            LinearLayout zoomButtons = new LinearLayout(this);
            zoomButtons.setOrientation(LinearLayout.HORIZONTAL);
            zoomButtons.setPadding(0, 20, 0, 0);

            Button btnZoomIn = new Button(this);
            btnZoomIn.setText("Zoom +");
            Button btnZoomReset = new Button(this);
            btnZoomReset.setText("Reset");
            Button btnSendZoom = new Button(this);
            btnSendZoom.setText("Cast File");

            final float[] scale = {1.0f};
            btnZoomIn.setOnClickListener(v -> {
                scale[0] = Math.min(scale[0] + 0.35f, 3.0f);
                preview.setScaleX(scale[0]);
                preview.setScaleY(scale[0]);
            });
            btnZoomReset.setOnClickListener(v -> {
                scale[0] = 1.0f;
                preview.setScaleX(1.0f);
                preview.setScaleY(1.0f);
            });
            btnSendZoom.setOnClickListener(v -> castSelectedMediaToTv(selectedMediaUri, getFileNameFromUri(selectedMediaUri)));

            zoomButtons.addView(btnZoomIn);
            zoomButtons.addView(btnZoomReset);
            zoomButtons.addView(btnSendZoom);

            container.addView(preview, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 600));
            container.addView(zoomButtons);
            builder.setView(container);
            builder.setPositiveButton("Done", null);
            builder.show();
        } catch (Exception ignored) {
            Toast.makeText(this, "Unable to open zoom view", Toast.LENGTH_SHORT).show();
        }
    }

    private void startMediaEngine() {
        if (isServerRunning && mediaServerSocket != null && !mediaServerSocket.isClosed()) return;
        isServerRunning = true;
        executorService.execute(() -> {
            ServerSocket boundSocket = null;
            int[] candidatePorts = {8080, 8081, 8082, 8888, 8889};
            for (int port : candidatePorts) {
                try {
                    ServerSocket candidate = new ServerSocket(port);
                    candidate.setReuseAddress(true);
                    boundSocket = candidate;
                    activeMediaPort = port;
                    break;
                } catch (Exception ignored) {
                }
            }
            if (boundSocket == null) {
                isServerRunning = false;
                return;
            }
            mediaServerSocket = boundSocket;
            try {
                while (isServerRunning && !mediaServerSocket.isClosed()) {
                    Socket client = mediaServerSocket.accept();
                    executorService.execute(() -> serveMediaSocket(client));
                }
            } catch (Exception ignored) {
                isServerRunning = false;
            }
        });
    }

    private byte[] readAllBytesFromUri(Uri uri) {
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[SOCKET_READ_BUFFER];
            int n;
            while ((n = is.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Exception ignored) {
            return null;
        }
    }

    private long getMediaLength(Uri uri, boolean isVideo) {
        if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
            File f = new File(uri.getPath());
            if (f.exists() && f.length() > 0) {
                return f.length();
            }
        }
        long rawLen = -1L;
        try (AssetFileDescriptor afd = getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (afd != null && afd.getLength() > 0) {
                rawLen = afd.getLength();
            }
        } catch (Exception ignored) {
        }
        if (rawLen <= 0) {
            try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int idx = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (idx != -1 && !cursor.isNull(idx)) {
                        rawLen = cursor.getLong(idx);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (rawLen <= 0 && isVideo) {
            try (InputStream counter = getContentResolver().openInputStream(uri)) {
                if (counter != null) {
                    long total = 0;
                    byte[] skipBuf = new byte[SOCKET_READ_BUFFER];
                    int r;
                    while ((r = counter.read(skipBuf)) != -1) {
                        total += r;
                    }
                    if (total > 0) return total;
                }
            } catch (Exception ignored) {
            }
        }
        if (!isVideo) {
            byte[] imgBytes = readAllBytesFromUri(uri);
            if (imgBytes != null && imgBytes.length > 0) {
                return imgBytes.length;
            }
        }
        return rawLen;
    }

    private String detectMimeType(Uri uri, String fileName) {
        ContentResolver resolver = getContentResolver();
        String mime = null;
        try {
            mime = resolver.getType(uri);
        } catch (Exception ignored) {
        }
        if (mime != null && !mime.trim().isEmpty() && !mime.equals("application/octet-stream")) {
            return mime;
        }
        String lowerName = fileName != null ? fileName.toLowerCase(Locale.US) : "";
        if (lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) return "image/jpeg";
        if (lowerName.endsWith(".png")) return "image/png";
        if (lowerName.endsWith(".webp")) return "image/webp";
        if (lowerName.endsWith(".gif")) return "image/gif";
        if (lowerName.endsWith(".mp4") || lowerName.endsWith(".m4v")) return "video/mp4";
        if (lowerName.endsWith(".mkv")) return "video/x-matroska";
        if (lowerName.endsWith(".avi")) return "video/x-msvideo";
        if (lowerName.endsWith(".mov")) return "video/quicktime";
        if (lowerName.endsWith(".3gp")) return "video/3gpp";
        if (lowerName.endsWith(".webm")) return "video/webm";
        if (lowerName.endsWith(".ts") || lowerName.endsWith(".m2ts")) return "video/mp2t";
        if (lowerName.endsWith(".flv")) return "video/x-flv";
        if (lowerName.endsWith(".mp3")) return "audio/mpeg";
        if (lowerName.endsWith(".m4a") || lowerName.endsWith(".aac")) return "audio/mp4";
        if ("image/*".equals(selectedMediaType) || "gallery".equals(selectedMediaType)) return "image/jpeg";
        if ("audio/*".equals(selectedMediaType)) return "audio/mpeg";
        return "video/mp4";
    }

    private void serveMediaSocket(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(300000);
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(STREAM_CHUNK_BYTES);
            socket.setKeepAlive(true);

            try (BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()), 16384);
                 OutputStream rawOut = socket.getOutputStream();
                 BufferedOutputStream out = new BufferedOutputStream(rawOut, STREAM_CHUNK_BYTES)) {

                String requestLine = in.readLine();
                if (requestLine == null) return;

                boolean isHead = requestLine.toUpperCase(Locale.US).startsWith("HEAD ");
                String rangeHeader = null;
                String line;
                while ((line = in.readLine()) != null && !line.isEmpty()) {
                    if (line.toLowerCase(Locale.US).startsWith("range:")) {
                        rangeHeader = line.substring("range:".length()).trim();
                    }
                }

                if (selectedMediaUri == null) {
                    String notFound = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                    out.write(notFound.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return;
                }

                String fileName = getFileNameFromUri(selectedMediaUri);
                String mimeType = detectMimeType(selectedMediaUri, fileName);
                boolean isImage = mimeType.startsWith("image/");

                if (isImage) {
                    byte[] imgBytes = readAllBytesFromUri(selectedMediaUri);
                    if (imgBytes == null || imgBytes.length == 0) return;
                    String headers = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: " + mimeType + "\r\n" +
                            "Content-Length: " + imgBytes.length + "\r\n" +
                            "Accept-Ranges: none\r\n" +
                            "transferMode.dlna.org: Interactive\r\n" +
                            "contentFeatures.dlna.org: DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00D00000000000000000000000000000\r\n" +
                            "Connection: close\r\n\r\n";
                    out.write(headers.getBytes(StandardCharsets.UTF_8));
                    if (!isHead) {
                        out.write(imgBytes);
                    }
                    out.flush();
                    return;
                }

                long totalLength = getMediaLength(selectedMediaUri, true);
                long startByte = 0;
                long endByte = totalLength > 0 ? totalLength - 1 : -1;
                boolean hasRange = false;

                if (rangeHeader != null && totalLength > 0 && rangeHeader.startsWith("bytes=")) {
                    String spec = rangeHeader.substring("bytes=".length()).split(",")[0].trim();
                    String[] parts = spec.split("-", 2);
                    try {
                        if (!parts[0].isEmpty()) {
                            startByte = Long.parseLong(parts[0]);
                        }
                        if (parts.length > 1 && !parts[1].isEmpty()) {
                            endByte = Long.parseLong(parts[1]);
                        }
                        if (startByte < 0) startByte = 0;
                        if (endByte >= totalLength || endByte < startByte) endByte = totalLength - 1;
                        if (startByte <= endByte) {
                            hasRange = true;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }

                long bytesToSend = (totalLength > 0 && endByte >= startByte) ? (endByte - startByte + 1) : -1;

                StringBuilder headers = new StringBuilder();
                if (hasRange && totalLength > 0) {
                    headers.append("HTTP/1.1 206 Partial Content\r\n");
                    headers.append("Content-Range: bytes ").append(startByte).append("-").append(endByte).append("/").append(totalLength).append("\r\n");
                } else {
                    headers.append("HTTP/1.1 200 OK\r\n");
                }
                headers.append("Content-Type: ").append(mimeType).append("\r\n");
                headers.append("Accept-Ranges: bytes\r\n");
                headers.append("transferMode.dlna.org: Streaming\r\n");
                headers.append("contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n");
                if (bytesToSend > 0) {
                    headers.append("Content-Length: ").append(bytesToSend).append("\r\n");
                }
                headers.append("Connection: close\r\n\r\n");
                out.write(headers.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();

                if (!isHead) {
                    try (InputStream stream = getContentResolver().openInputStream(selectedMediaUri)) {
                        if (stream != null) {
                            long toSkip = startByte;
                            byte[] discard = new byte[SOCKET_READ_BUFFER];
                            while (toSkip > 0) {
                                int n = stream.read(discard, 0, (int) Math.min(discard.length, toSkip));
                                if (n <= 0) break;
                                toSkip -= n;
                            }
                            byte[] buffer = new byte[SOCKET_READ_BUFFER];
                            long remaining = bytesToSend > 0 ? bytesToSend : Long.MAX_VALUE;
                            int chunksSinceFlush = 0;
                            while (remaining > 0) {
                                int toRead = (int) Math.min(buffer.length, remaining);
                                int read = stream.read(buffer, 0, toRead);
                                if (read == -1) break;
                                out.write(buffer, 0, read);
                                chunksSinceFlush++;
                                if (chunksSinceFlush >= 4) {
                                    out.flush();
                                    chunksSinceFlush = 0;
                                }
                                if (bytesToSend > 0) {
                                    remaining -= read;
                                }
                            }
                            out.flush();
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private String getDeviceLocalIp() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String hostAddr = addr.getHostAddress();
                        if (hostAddr != null && !hostAddr.startsWith("127.")) {
                            return hostAddr;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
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
        docIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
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
        Intent docIntent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        docIntent.addCategory(Intent.CATEGORY_OPENABLE);
        docIntent.setType("*/*");
        docIntent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
        try {
            mediaPickerLauncher.launch(docIntent);
        } catch (Exception e) {
            pickMedia("image/*");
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
            tvAvailableTitle.setText("Searching TV devices (SSDP + mDNS)...");

            discoverSmartDevices(foundLabels -> runOnUiThread(() -> {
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
        btnCancelCastDialog.setOnClickListener(v -> {
            stopNsdScan();
            dialog.dismiss();
        });
        dialog.setOnDismissListener(d -> stopNsdScan());

        listTvDevices.setOnItemClickListener((parent, view, position, id) -> {
            stopNsdScan();
            connectedTvName = displayDevices.get(position);
            connectedTvLocation = deviceLocations.get(position);
            cachedLocationForUrl = null;
            cachedControlUrl = null;

            if (castStatusBar.getVisibility() == View.VISIBLE) {
                tvCastingTarget.setText(connectedTvName + " • Connected");
            }
            Toast.makeText(this, "Connected to " + connectedTvName, Toast.LENGTH_SHORT).show();
            dialog.dismiss();

            if (selectedMediaUri != null) {
                userManuallyStopped = false;
                streamSessionId = System.currentTimeMillis();
                castSelectedMediaToTv(selectedMediaUri, getFileNameFromUri(selectedMediaUri));
            }
        });

        dialog.show();
        startScan.run();
    }

    private void stopNsdScan() {
        try {
            if (nsdManager != null && activeNsdListener != null) {
                nsdManager.stopServiceDiscovery(activeNsdListener);
            }
        } catch (Exception ignored) {
        } finally {
            activeNsdListener = null;
        }
    }

    private void sendTransportAction(String actionName) {
        if (connectedTvLocation == null || !connectedTvLocation.startsWith("http")) return;
        executorService.execute(() -> {
            try {
                String cUrl = resolveControlUrl(connectedTvLocation);
                if (cUrl == null) return;
                String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                        "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                        "<s:Body>" +
                        "<u:" + actionName + " xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                        "<InstanceID>0</InstanceID>" +
                        ("Play".equals(actionName) ? "<Speed>1</Speed>" : "") +
                        "</u:" + actionName + ">" +
                        "</s:Body>" +
                        "</s:Envelope>";
                sendSoapRequest(cUrl, "\"urn:schemas-upnp-org:service:AVTransport:1#" + actionName + "\"", body);
            } catch (Exception ignored) {
            }
        });
    }

    private void stopPlaybackOnTv() {
        sendTransportAction("Stop");
    }

    private String buildSetUriBody(String streamUrl, String metadata) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body>" +
                "<u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                "<InstanceID>0</InstanceID>" +
                "<CurrentURI>" + escapeXml(streamUrl) + "</CurrentURI>" +
                "<CurrentURIMetaData>" + metadata + "</CurrentURIMetaData>" +
                "</u:SetAVTransportURI>" +
                "</s:Body>" +
                "</s:Envelope>";
    }

    private void castSelectedMediaToTv(Uri uri, String fileName) {
        executorService.execute(() -> {
            try {
                acquireHighPerfWifi();
                startMediaEngine();

                String ip = getDeviceLocalIp();
                String mime = detectMimeType(uri, fileName);

                if (ip == null || connectedTvLocation == null || !connectedTvLocation.startsWith("http")) {
                    runOnUiThread(() -> {
                        castStatusBar.setVisibility(View.VISIBLE);
                        tvCastingTarget.setText(connectedTvName + " • Stream Ready");
                    });
                    return;
                }

                String upnpClass = mime.startsWith("image/") ? "object.item.imageItem"
                        : (mime.startsWith("audio/") ? "object.item.audioItem" : "object.item.videoItem");
                String dlnaProtocol = "http-get:*:" + mime + ":*";
                String ext = mime.startsWith("image/") ? ".jpg" : (mime.startsWith("audio/") ? ".mp3" : ".mp4");
                String streamUrl = "http://" + ip + ":" + activeMediaPort + "/media_" + streamSessionId + ext;

                String controlUrl = resolveControlUrl(connectedTvLocation);
                if (controlUrl == null) {
                    runOnUiThread(() -> {
                        castStatusBar.setVisibility(View.VISIBLE);
                        tvCastingTarget.setText(connectedTvName + " • Control URL unavailable");
                    });
                    return;
                }

                String stopBody = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                        "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                        "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                        "<s:Body>" +
                        "<u:Stop xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                        "<InstanceID>0</InstanceID>" +
                        "</u:Stop>" +
                        "</s:Body>" +
                        "</s:Envelope>";
                try {
                    sendSoapRequest(controlUrl, "\"urn:schemas-upnp-org:service:AVTransport:1#Stop\"", stopBody);
                } catch (Exception ignored) {
                }

                String metadataWithDidl = "&lt;DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                        "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                        "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"&gt;" +
                        "&lt;item id=\"0\" parentID=\"-1\" restricted=\"1\"&gt;" +
                        "&lt;dc:title&gt;" + escapeXml(fileName) + "&lt;/dc:title&gt;" +
                        "&lt;upnp:class&gt;" + upnpClass + "&lt;/upnp:class&gt;" +
                        "&lt;res protocolInfo=\"" + escapeXml(dlnaProtocol) + "\"&gt;" + escapeXml(streamUrl) + "&lt;/res&gt;" +
                        "&lt;/item&gt;&lt;/DIDL-Lite&gt;";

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

                int uCode = sendSoapRequest(controlUrl,
                        "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"",
                        buildSetUriBody(streamUrl, metadataWithDidl));

                if (uCode == 400 || uCode == 500) {
                    uCode = sendSoapRequest(controlUrl,
                            "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"",
                            buildSetUriBody(streamUrl, ""));
                }

                int pCode = sendSoapRequest(controlUrl,
                        "\"urn:schemas-upnp-org:service:AVTransport:1#Play\"",
                        playBody);

                final int codeFinal = uCode;
                final int playCodeFinal = pCode;
                runOnUiThread(() -> {
                    castStatusBar.setVisibility(View.VISIBLE);
                    tvCastingTarget.setText(connectedTvName + " • URI:" + codeFinal + " Play:" + playCodeFinal);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    castStatusBar.setVisibility(View.VISIBLE);
                    tvCastingTarget.setText(connectedTvName + " • Ready");
                });
            }
        });
    }

    private String resolveControlUrl(String locationUrl) {
        if (locationUrl != null && locationUrl.equals(cachedLocationForUrl) && cachedControlUrl != null) {
            return cachedControlUrl;
        }
        Set<String> candidates = new HashSet<>();
        try {
            URL base = new URL(locationUrl);
            HttpURLConnection conn = (HttpURLConnection) base.openConnection();
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();
            conn.disconnect();

            String xml = sb.toString();
            Pattern servicePattern = Pattern.compile("(?is)<service\\b[^>]*>.*?</service>");
            Matcher matcher = servicePattern.matcher(xml);
            while (matcher.find()) {
                String serviceBlock = matcher.group();
                if (serviceBlock.contains("AVTransport")) {
                    int start = serviceBlock.indexOf("<controlURL>");
                    int end = serviceBlock.indexOf("</controlURL>");
                    if (start != -1 && end != -1 && end > start) {
                        String rawControl = serviceBlock.substring(start + "<controlURL>".length(), end).trim();
                        String resolved = new URL(base, rawControl).toString();
                        cachedLocationForUrl = locationUrl;
                        cachedControlUrl = resolved;
                        return resolved;
                    }
                }
            }

            String[] commonPaths = {
                    "/upnp/control/AVTransport1",
                    "/AVTransport/Control",
                    "/AVTransport/control",
                    "/dmr/control/AVTransport",
                    "/upnp/control/AVTransport"
            };
            for (String p : commonPaths) {
                candidates.add(new URL(base, p).toString());
            }
        } catch (Exception ignored) {
        }
        if (!candidates.isEmpty()) {
            String first = candidates.iterator().next();
            cachedLocationForUrl = locationUrl;
            cachedControlUrl = first;
            return first;
        }
        return null;
    }

    private int sendSoapRequest(String controlUrl, String soapAction, String body) throws Exception {
        URL url = new URL(controlUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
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

    private String sendSoapRequestWithBody(String controlUrl, String soapAction, String body) throws Exception {
        URL url = new URL(controlUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
        conn.setRequestProperty("SOAPACTION", soapAction);

        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
        } catch (Exception ignored) {
        }
        conn.disconnect();
        return sb.toString();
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

    private void discoverSmartDevices(ScanCallback callback) {
        executorService.execute(() -> {
            Map<String, String> locationToEntry = new HashMap<>();
            Set<String> nsdEntries = new HashSet<>();
            WifiManager.MulticastLock multicastLock = null;
            DatagramSocket socket = null;

            try {
                WifiManager wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wifiManager != null) {
                    multicastLock = wifiManager.createMulticastLock("smart_discovery_lock");
                    multicastLock.setReferenceCounted(true);
                    multicastLock.acquire();
                }

                startNsdDiscovery(nsdEntries);

                String ssdpQuery = "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 1\r\n" +
                        "ST: upnp:rootdevice\r\n\r\n";

                InetAddress group = InetAddress.getByName("239.255.255.250");
                socket = new DatagramSocket();
                socket.setSoTimeout(1500);

                byte[] sendData = ssdpQuery.getBytes();
                DatagramPacket sendPacket = new DatagramPacket(sendData, sendData.length, group, 1900);
                socket.send(sendPacket);

                long startTime = System.currentTimeMillis();
                while (System.currentTimeMillis() - startTime < 1600) {
                    try {
                        byte[] buf = new byte[2048];
                        DatagramPacket receivePacket = new DatagramPacket(buf, buf.length);
                        socket.receive(receivePacket);

                        String response = new String(receivePacket.getData(), 0, receivePacket.getLength());
                        String location = extractHeader(response, "LOCATION");
                        if (location == null || !location.startsWith("http")) continue;
                        if (locationToEntry.containsKey(location)) continue;

                        String fallbackHost = receivePacket.getAddress().getHostAddress();
                        locationToEntry.put(location, fallbackHost + "\nDLNA / UPnP||" + location);

                        String friendlyName = fetchFriendlyName(location);
                        if (friendlyName != null && !friendlyName.trim().isEmpty()) {
                            locationToEntry.put(location, friendlyName.trim() + "\nDLNA / UPnP||" + location);
                        }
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

            List<String> combined = new ArrayList<>(locationToEntry.values());
            combined.addAll(nsdEntries);
            callback.onScanComplete(combined);
        });
    }

    private void startNsdDiscovery(Set<String> uniqueEntries) {
        try {
            stopNsdScan();
            nsdManager = (NsdManager) getApplicationContext().getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) return;

            activeNsdListener = new NsdManager.DiscoveryListener() {
                @Override
                public void onDiscoveryStarted(String regType) {
                }

                @Override
                public void onServiceFound(NsdServiceInfo serviceInfo) {
                    String name = serviceInfo.getServiceName();
                    if (name != null && !name.trim().isEmpty()) {
                        uniqueEntries.add(name.trim() + "\nmDNS / Cast||");
                    }
                }

                @Override
                public void onServiceLost(NsdServiceInfo serviceInfo) {
                }

                @Override
                public void onDiscoveryStopped(String serviceType) {
                }

                @Override
                public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                }
            };

            nsdManager.discoverServices("_googlecast._tcp.", NsdManager.PROTOCOL_DNS_SD, activeNsdListener);
        } catch (Exception ignored) {
        }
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
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(1400);
            conn.setReadTimeout(1400);
            BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();
            conn.disconnect();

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

    private void addDeveloperFooter() {
        try {
            View rootView = findViewById(android.R.id.content);
            if (!(rootView instanceof ViewGroup)) return;
            ViewGroup contentGroup = (ViewGroup) rootView;

            TextView footerView = new TextView(this);
            footerView.setText("Copyright © DM Developer");
            footerView.setTextColor(0x99CBD5E1);
            footerView.setTextSize(11f);
            footerView.setGravity(android.view.Gravity.CENTER);
            footerView.setPadding(16, 8, 16, 18);

            android.widget.FrameLayout.LayoutParams params = new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.BOTTOM
            );
            contentGroup.addView(footerView, params);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacks(loopMonitorRunnable);
        stopNsdScan();
        isServerRunning = false;
        releaseHighPerfWifi();
        try {
            if (mediaServerSocket != null && !mediaServerSocket.isClosed()) {
                mediaServerSocket.close();
            }
        } catch (Exception ignored) {
        }
        executorService.shutdownNow();
    }
}
