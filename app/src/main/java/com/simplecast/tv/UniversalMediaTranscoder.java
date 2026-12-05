package com.simplecast.tv;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.view.Surface;

import java.io.File;
import java.nio.ByteBuffer;

public class UniversalMediaTranscoder {

    public interface ProgressListener {
        void onStatus(String message);
    }

    public static File prepareUniversalVideo(Context context, Uri sourceUri, ProgressListener listener) {
        if (context == null || sourceUri == null) return null;

        File outFile = new File(context.getCacheDir(), "universal_tv_stream.mp4");
        if (outFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            outFile.delete();
        }

        if (!needsTranscoding(context, sourceUri)) {
            if (listener != null) listener.onStatus("Direct Stream Ready");
            return null;
        }

        if (listener != null) listener.onStatus("Normalizing video for TV...");

        MediaExtractor videoExtractor = null;
        MediaExtractor audioExtractor = null;
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        boolean muxerStarted = false;

        try {
            videoExtractor = new MediaExtractor();
            videoExtractor.setDataSource(context, sourceUri, null);

            int videoTrackIdx = selectTrack(videoExtractor, "video/");
            if (videoTrackIdx < 0) return null;

            videoExtractor.selectTrack(videoTrackIdx);
            MediaFormat inputVideoFormat = videoExtractor.getTrackFormat(videoTrackIdx);
            String inputMime = inputVideoFormat.getString(MediaFormat.KEY_MIME);
            if (inputMime == null) return null;

            int srcWidth = inputVideoFormat.containsKey(MediaFormat.KEY_WIDTH)
                    ? inputVideoFormat.getInteger(MediaFormat.KEY_WIDTH) : 1280;
            int srcHeight = inputVideoFormat.containsKey(MediaFormat.KEY_HEIGHT)
                    ? inputVideoFormat.getInteger(MediaFormat.KEY_HEIGHT) : 720;

            int rotation = 0;
            if (inputVideoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                rotation = inputVideoFormat.getInteger(MediaFormat.KEY_ROTATION);
            }

            int maxDim = 1280;
            int outWidth = srcWidth;
            int outHeight = srcHeight;
            if (srcWidth > maxDim || srcHeight > maxDim) {
                float scale = Math.min((float) maxDim / srcWidth, (float) maxDim / srcHeight);
                outWidth = Math.round(srcWidth * scale);
                outHeight = Math.round(srcHeight * scale);
            }
            outWidth = Math.max(16, (outWidth / 16) * 16);
            outHeight = Math.max(16, (outHeight / 16) * 16);

            MediaFormat outputVideoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outWidth, outHeight);
            outputVideoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            outputVideoFormat.setInteger(MediaFormat.KEY_BIT_RATE, 2000000);
            outputVideoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            outputVideoFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(outputVideoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface encoderInputSurface = encoder.createInputSurface();
            encoder.start();

            decoder = MediaCodec.createDecoderByType(inputMime);
            decoder.configure(inputVideoFormat, encoderInputSurface, null, 0);
            decoder.start();

            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation != 0) {
                muxer.setOrientationHint(rotation);
            }

            audioExtractor = new MediaExtractor();
            audioExtractor.setDataSource(context, sourceUri, null);
            int audioTrackIdx = selectTrack(audioExtractor, "audio/");
            int muxerAudioTrack = -1;
            if (audioTrackIdx >= 0) {
                audioExtractor.selectTrack(audioTrackIdx);
                MediaFormat audioFormat = audioExtractor.getTrackFormat(audioTrackIdx);
                String aMime = audioFormat.getString(MediaFormat.KEY_MIME);
                if (MediaFormat.MIMETYPE_AUDIO_AAC.equals(aMime)) {
                    muxerAudioTrack = muxer.addTrack(audioFormat);
                } else {
                    audioTrackIdx = -1;
                }
            }

            MediaCodec.BufferInfo decoderInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encoderInfo = new MediaCodec.BufferInfo();
            boolean extractorDone = false;
            boolean decoderDone = false;
            boolean encoderDone = false;
            int muxerVideoTrack = -1;

            long startTimeMs = System.currentTimeMillis();

            while (!encoderDone) {
                if (System.currentTimeMillis() - startTimeMs > 30000L) {
                    break;
                }

                if (!extractorDone) {
                    int inIdx = decoder.dequeueInputBuffer(5000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                        int sampleSize = inBuf != null ? videoExtractor.readSampleData(inBuf, 0) : -1;
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            extractorDone = true;
                        } else {
                            long pts = videoExtractor.getSampleTime();
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0);
                            videoExtractor.advance();
                        }
                    }
                }

                if (!decoderDone) {
                    int outIdx = decoder.dequeueOutputBuffer(decoderInfo, 5000);
                    if (outIdx >= 0) {
                        boolean render = decoderInfo.size > 0;
                        decoder.releaseOutputBuffer(outIdx, render);
                        if ((decoderInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoder.signalEndOfInputStream();
                            decoderDone = true;
                        }
                    }
                }

                int encOutIdx = encoder.dequeueOutputBuffer(encoderInfo, 5000);
                if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        muxerVideoTrack = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (encOutIdx >= 0) {
                    ByteBuffer encodedData = encoder.getOutputBuffer(encOutIdx);
                    if ((encoderInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        encoderInfo.size = 0;
                    }
                    if (encoderInfo.size > 0 && muxerStarted && encodedData != null) {
                        encodedData.position(encoderInfo.offset);
                        encodedData.limit(encoderInfo.offset + encoderInfo.size);
                        muxer.writeSampleData(muxerVideoTrack, encodedData, encoderInfo);
                    }
                    encoder.releaseOutputBuffer(encOutIdx, false);
                    if ((encoderInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoderDone = true;
                    }
                }
            }

            if (!encoderDone && muxerStarted) {
                try {
                    encoder.signalEndOfInputStream();
                    int drainTries = 0;
                    while (drainTries < 20) {
                        int encOutIdx = encoder.dequeueOutputBuffer(encoderInfo, 3000);
                        if (encOutIdx >= 0) {
                            ByteBuffer encodedData = encoder.getOutputBuffer(encOutIdx);
                            if ((encoderInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                encoderInfo.size = 0;
                            }
                            if (encoderInfo.size > 0 && encodedData != null) {
                                encodedData.position(encoderInfo.offset);
                                encodedData.limit(encoderInfo.offset + encoderInfo.size);
                                muxer.writeSampleData(muxerVideoTrack, encodedData, encoderInfo);
                            }
                            encoder.releaseOutputBuffer(encOutIdx, false);
                            if ((encoderInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break;
                            }
                        } else {
                            drainTries++;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            if (muxerStarted && muxerAudioTrack >= 0 && audioTrackIdx >= 0) {
                ByteBuffer audioBuf = ByteBuffer.allocate(256 * 1024);
                MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
                while (true) {
                    int sampleSize = audioExtractor.readSampleData(audioBuf, 0);
                    if (sampleSize < 0) break;
                    audioInfo.offset = 0;
                    audioInfo.size = sampleSize;
                    audioInfo.presentationTimeUs = audioExtractor.getSampleTime();
                    audioInfo.flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
                            ? audioExtractor.getSampleFlags() : 0;
                    muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo);
                    audioExtractor.advance();
                }
            }

            if (muxerStarted) {
                muxer.stop();
                muxerStarted = false;
            }

            if (outFile.exists() && outFile.length() > 32768) {
                if (listener != null) listener.onStatus("Normalized Stream Ready");
                return outFile;
            }
        } catch (Exception ignored) {
        } finally {
            try { if (decoder != null) { decoder.stop(); decoder.release(); } } catch (Exception ignored) {}
            try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Exception ignored) {}
            try { if (muxer != null) { if (muxerStarted) { try { muxer.stop(); } catch (Exception ignored) {} } muxer.release(); } } catch (Exception ignored) {}
            try { if (videoExtractor != null) { videoExtractor.release(); } } catch (Exception ignored) {}
            try { if (audioExtractor != null) { audioExtractor.release(); } } catch (Exception ignored) {}
        }

        if (outFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            outFile.delete();
        }
        return null;
    }

    private static boolean needsTranscoding(Context context, Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, uri);
            String wStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String bitrateStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE);
            String mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);

            int w = wStr != null ? Integer.parseInt(wStr) : 0;
            int h = hStr != null ? Integer.parseInt(hStr) : 0;
            long bitrate = bitrateStr != null ? Long.parseLong(bitrateStr) : 0L;

            if (h > w) return true;
            if (w > 1280 || h > 720) return true;
            if (bitrate > 4500000L) return true;
            if (mime != null && !mime.contains("mp4")) return true;
        } catch (Exception ignored) {
            return true;
        } finally {
            try { retriever.release(); } catch (Exception ignored) {}
        }
        return false;
    }

    private static int selectTrack(MediaExtractor extractor, String prefix) {
        int numTracks = extractor.getTrackCount();
        for (int i = 0; i < numTracks; i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }
}
