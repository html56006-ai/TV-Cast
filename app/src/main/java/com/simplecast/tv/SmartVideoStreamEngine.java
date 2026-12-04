package com.simplecast.tv;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SmartVideoStreamEngine {

    private static final int BUFFER_SIZE = 1048576; // 1 MB fast buffer
    private static final long FAST_HEADSTART_BYTES = 16L * 1024L * 1024L; // 16 MB initial headstart
    private static final ExecutorService PREFETCH_POOL = Executors.newCachedThreadPool();

    private static volatile File activeCacheFile = null;
    private static volatile Uri activeSourceUri = null;
    private static volatile boolean prefetchComplete = false;

    public static synchronized void startPrefetch(Context context, Uri uri) {
        if (context == null || uri == null) return;
        if (uri.equals(activeSourceUri) && activeCacheFile != null && activeCacheFile.exists()) {
            return;
        }
        activeSourceUri = uri;
        prefetchComplete = false;

        final Context appContext = context.getApplicationContext();
        final File cacheFile = new File(appContext.getCacheDir(), "smart_cast_video_cache.bin");
        activeCacheFile = cacheFile;

        PREFETCH_POOL.execute(() -> {
            try {
                if (cacheFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    cacheFile.delete();
                }
                try (InputStream in = appContext.getContentResolver().openInputStream(uri);
                     FileOutputStream fos = new FileOutputStream(cacheFile);
                     BufferedOutputStream bos = new BufferedOutputStream(fos, BUFFER_SIZE)) {
                    if (in == null) return;
                    byte[] buf = new byte[BUFFER_SIZE];
                    int read;
                    while ((read = in.read(buf, 0, buf.length)) != -1) {
                        bos.write(buf, 0, read);
                    }
                    bos.flush();
                    prefetchComplete = true;
                }
            } catch (Exception ignored) {
            }
        });
    }

    public static void streamRangeToOutput(
            Context context,
            Uri uri,
            long startByte,
            long bytesToSend,
            OutputStream out
    ) throws Exception {
        File cache = activeCacheFile;
        if (uri != null && uri.equals(activeSourceUri) && cache != null && cache.exists()) {
            long minReadyBytes = Math.min(FAST_HEADSTART_BYTES, startByte + BUFFER_SIZE);
            long deadline = System.currentTimeMillis() + 20000L;
            while (!prefetchComplete && cache.length() < minReadyBytes && System.currentTimeMillis() < deadline) {
                Thread.sleep(80L);
            }

            try (RandomAccessFile raf = new RandomAccessFile(cache, "r")) {
                long fileLen = raf.length();
                if (startByte < fileLen) {
                    raf.seek(startByte);
                    byte[] buf = new byte[BUFFER_SIZE];
                    long remaining = bytesToSend > 0 ? bytesToSend : Long.MAX_VALUE;
                    while (remaining > 0) {
                        int toRead = (int) Math.min(buf.length, remaining);
                        int read = raf.read(buf, 0, toRead);
                        if (read == -1) {
                            if (!prefetchComplete && System.currentTimeMillis() < deadline) {
                                Thread.sleep(80L);
                                continue;
                            }
                            break;
                        }
                        out.write(buf, 0, read);
                        out.flush();
                        if (bytesToSend > 0) {
                            remaining -= read;
                        }
                    }
                    return;
                }
            } catch (Exception ignored) {
            }
        }

        try (InputStream stream = context.getContentResolver().openInputStream(uri)) {
            if (stream == null) return;
            long toSkip = startByte;
            byte[] discard = new byte[BUFFER_SIZE];
            while (toSkip > 0) {
                int n = stream.read(discard, 0, (int) Math.min(discard.length, toSkip));
                if (n <= 0) break;
                toSkip -= n;
            }
            byte[] buffer = new byte[BUFFER_SIZE];
            long remaining = bytesToSend > 0 ? bytesToSend : Long.MAX_VALUE;
            while (remaining > 0) {
                int toRead = (int) Math.min(buffer.length, remaining);
                int read = stream.read(buffer, 0, toRead);
                if (read == -1) break;
                out.write(buffer, 0, read);
                out.flush();
                if (bytesToSend > 0) {
                    remaining -= read;
                }
            }
        }
    }

    public static void clearCache() {
        prefetchComplete = false;
        activeSourceUri = null;
        File cache = activeCacheFile;
        activeCacheFile = null;
        if (cache != null && cache.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cache.delete();
        }
    }
}
