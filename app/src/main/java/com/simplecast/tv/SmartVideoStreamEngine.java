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

    private static final int BUFFER_SIZE = 524288; // 512 KB
    private static final ExecutorService ENGINE_POOL = Executors.newCachedThreadPool();

    private static volatile File readyStreamFile = null;
    private static volatile Uri activeSourceUri = null;
    private static volatile boolean fileFullyReady = false;

    public static synchronized void prepareStreamBlocking(
            Context context,
            Uri uri,
            UniversalMediaTranscoder.ProgressListener listener
    ) {
        if (context == null || uri == null) return;
        if (uri.equals(activeSourceUri) && readyStreamFile != null && readyStreamFile.exists() && fileFullyReady) {
            if (listener != null) listener.onStatus("Ready");
            return;
        }

        activeSourceUri = uri;
        fileFullyReady = false;
        readyStreamFile = null;

        Context appContext = context.getApplicationContext();

        try {
            File rawMirror = new File(appContext.getCacheDir(), "fast_direct_stream.mp4");
            if (rawMirror.exists()) {
                //noinspection ResultOfMethodCallIgnored
                rawMirror.delete();
            }

            try (InputStream in = appContext.getContentResolver().openInputStream(uri);
                 FileOutputStream fos = new FileOutputStream(rawMirror);
                 BufferedOutputStream bos = new BufferedOutputStream(fos, BUFFER_SIZE)) {
                if (in != null) {
                    byte[] buf = new byte[BUFFER_SIZE];
                    int read;
                    while ((read = in.read(buf, 0, buf.length)) != -1) {
                        bos.write(buf, 0, read);
                    }
                    bos.flush();
                }
            }

            if (rawMirror.exists() && rawMirror.length() > 0) {
                readyStreamFile = rawMirror;
                fileFullyReady = true;
                if (listener != null) listener.onStatus("Direct Stream Ready");
            }

            ENGINE_POOL.execute(() -> {
                try {
                    File transcoded = UniversalMediaTranscoder.prepareUniversalVideo(appContext, uri, listener);
                    if (transcoded != null && transcoded.exists() && transcoded.length() > 32768
                            && uri.equals(activeSourceUri)) {
                        readyStreamFile = transcoded;
                        fileFullyReady = true;
                    }
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    public static void prepareStreamAsync(
            Context context,
            Uri uri,
            UniversalMediaTranscoder.ProgressListener listener
    ) {
        ENGINE_POOL.execute(() -> prepareStreamBlocking(context, uri, listener));
    }

    public static long getPreparedLength(Uri uri, long fallbackLength) {
        File f = readyStreamFile;
        if (uri != null && uri.equals(activeSourceUri) && f != null && f.exists() && fileFullyReady && f.length() > 0) {
            return f.length();
        }
        return fallbackLength;
    }

    public static void streamRangeToOutput(
            Context context,
            Uri uri,
            long startByte,
            long bytesToSend,
            OutputStream out
    ) throws Exception {
        long deadline = System.currentTimeMillis() + 10000L;
        while (uri != null && uri.equals(activeSourceUri) && (!fileFullyReady || readyStreamFile == null)
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(80L);
        }

        File target = readyStreamFile;
        if (uri != null && uri.equals(activeSourceUri) && target != null && target.exists() && fileFullyReady) {
            try (RandomAccessFile raf = new RandomAccessFile(target, "r")) {
                long fileLen = raf.length();
                if (startByte < fileLen) {
                    raf.seek(startByte);
                    byte[] buf = new byte[BUFFER_SIZE];
                    long remaining = bytesToSend > 0 ? bytesToSend : Long.MAX_VALUE;
                    while (remaining > 0) {
                        int toRead = (int) Math.min(buf.length, remaining);
                        int read = raf.read(buf, 0, toRead);
                        if (read == -1) break;
                        out.write(buf, 0, read);
                        if (bytesToSend > 0) {
                            remaining -= read;
                        }
                    }
                    out.flush();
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
                if (bytesToSend > 0) {
                    remaining -= read;
                }
            }
            out.flush();
        }
    }

    public static void clearCache() {
        fileFullyReady = false;
        activeSourceUri = null;
        File f = readyStreamFile;
        readyStreamFile = null;
        if (f != null && f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
