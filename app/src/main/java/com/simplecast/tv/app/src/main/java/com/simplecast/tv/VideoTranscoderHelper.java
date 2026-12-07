package com.simplecast.tv;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;

import java.io.File;
import java.nio.ByteBuffer;

public class VideoTranscoderHelper {

    public static final String PROFILE_MP4_720 = "mp4_720";
    public static final String PROFILE_MP4_LOW = "mp4_low";
    public static final String PROFILE_LITE_MP4 = PROFILE_MP4_720;
    public static final String PROFILE_COMPAT_480 = PROFILE_MP4_LOW;
    public static final String PROFILE_AVI_COMPAT = PROFILE_MP4_LOW;

    public static File transcodeToMp4720(Context context, Uri sourceUri) {
        return transcodeWithProfile(context, sourceUri, PROFILE_MP4_720);
    }

    public static File transcodeToMp4Low(Context context, Uri sourceUri) {
        return transcodeWithProfile(context, sourceUri, PROFILE_MP4_LOW);
    }

    public static File transcodeWithProfile(Context context, Uri sourceUri, String profile) {
        if (context == null || sourceUri == null) return null;

        MediaExtractor videoExtractor = new MediaExtractor();
        MediaExtractor audioExtractor = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        File tempFile = null;

        try {
            videoExtractor.setDataSource(context, sourceUri, null);
            int videoTrackIndex = -1;
            int audioTrackIndex = -1;
            MediaFormat videoFormat = null;
            MediaFormat audioFormat = null;

            for (int i = 0; i < videoExtractor.getTrackCount(); i++) {
                MediaFormat format = videoExtractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (videoTrackIndex < 0 && mime.startsWith("video/")) {
                    videoTrackIndex = i;
                    videoFormat = format;
                } else if (audioTrackIndex < 0 && mime.startsWith("audio/")) {
                    audioTrackIndex = i;
                    audioFormat = format;
                }
            }

            if (videoTrackIndex < 0 || videoFormat == null) {
                return null;
            }

            int srcWidth = videoFormat.containsKey(MediaFormat.KEY_WIDTH)
                    ? videoFormat.getInteger(MediaFormat.KEY_WIDTH) : 1280;
            int srcHeight = videoFormat.containsKey(MediaFormat.KEY_HEIGHT)
                    ? videoFormat.getInteger(MediaFormat.KEY_HEIGHT) : 720;
            int rotation = videoFormat.containsKey(MediaFormat.KEY_ROTATION)
                    ? videoFormat.getInteger(MediaFormat.KEY_ROTATION) : 0;

            boolean isLowProfile = PROFILE_MP4_LOW.equals(profile);
            int maxDimAllowed = isLowProfile ? 480 : 720;
            int currentMaxDim = Math.max(srcWidth, srcHeight);
            String inputMime = videoFormat.getString(MediaFormat.KEY_MIME);

            if (MediaFormat.MIMETYPE_VIDEO_AVC.equals(inputMime) && currentMaxDim <= maxDimAllowed) {
                return null;
            }

            float scale = currentMaxDim > maxDimAllowed ? ((float) maxDimAllowed / currentMaxDim) : 1.0f;
            int targetWidth = Math.round(srcWidth * scale);
            int targetHeight = Math.round(srcHeight * scale);
            if (targetWidth % 2 != 0) targetWidth--;
            if (targetHeight % 2 != 0) targetHeight--;
            if (targetWidth < 16) targetWidth = isLowProfile ? 480 : 720;
            if (targetHeight < 16) targetHeight = isLowProfile ? 270 : 400;

            int targetBitrate = isLowProfile ? 750000 : 1500000;
            int targetFps = isLowProfile ? 24 : 25;

            MediaFormat encFormat = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, targetWidth, targetHeight);
            encFormat.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar);
            encFormat.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate);
            encFormat.setInteger(MediaFormat.KEY_FRAME_RATE, targetFps);
            encFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            decoder = MediaCodec.createDecoderByType(inputMime);
            decoder.configure(videoFormat, null, null, 0);
            decoder.start();

            videoExtractor.selectTrack(videoTrackIndex);

            boolean hasAudio = false;
            if (audioTrackIndex >= 0 && audioFormat != null) {
                audioExtractor.setDataSource(context, sourceUri, null);
                audioExtractor.selectTrack(audioTrackIndex);
                hasAudio = true;
            }

            File cacheDir = new File(context.getCacheDir(), "lite_cast");
            if (!cacheDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                cacheDir.mkdirs();
            }
            tempFile = new File(cacheDir, profile + "_" + System.currentTimeMillis() + ".mp4");
            muxer = new MediaMuxer(tempFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270) {
                muxer.setOrientationHint(rotation);
            }

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int muxerVideoTrack = -1;
            int muxerAudioTrack = -1;
            boolean muxerStarted = false;
            boolean inputDone = false;
            boolean decoderDone = false;
            boolean encoderDone = false;
            int framesWritten = 0;
            long lastPtsUs = 0L;
            long startMs = System.currentTimeMillis();
            long maxDurationMs = 25000L;

            while (!encoderDone && (System.currentTimeMillis() - startMs) < maxDurationMs) {
                if (!inputDone) {
                    int inIndex = decoder.dequeueInputBuffer(2000);
                    if (inIndex >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIndex);
                        int sampleSize = inBuf != null ? videoExtractor.readSampleData(inBuf, 0) : -1;
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, lastPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long pts = Math.max(0L, videoExtractor.getSampleTime());
                            lastPtsUs = pts;
                            decoder.queueInputBuffer(inIndex, 0, sampleSize, pts, 0);
                            videoExtractor.advance();
                        }
                    }
                }

                if (!decoderDone) {
                    int outIndex = decoder.dequeueOutputBuffer(info, 2000);
                    if (outIndex >= 0) {
                        ByteBuffer decOut = decoder.getOutputBuffer(outIndex);
                        MediaFormat decFmt = decoder.getOutputFormat(outIndex);

                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            int encIn = encoder.dequeueInputBuffer(2000);
                            if (encIn >= 0) {
                                encoder.queueInputBuffer(encIn, 0, 0, Math.max(lastPtsUs, info.presentationTimeUs), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            }
                            decoderDone = true;
                        } else if (decOut != null && info.size > 0) {
                            int encIn = encoder.dequeueInputBuffer(2000);
                            if (encIn >= 0) {
                                ByteBuffer encInBuf = encoder.getInputBuffer(encIn);
                                if (encInBuf != null) {
                                    encInBuf.clear();
                                    boolean ok = writeNormalizedFrame(
                                            decOut, info, decFmt, encInBuf, targetWidth, targetHeight);
                                    if (!ok) {
                                        cleanupPartialFile(tempFile);
                                        return null;
                                    }
                                    long pts = info.presentationTimeUs >= 0 ? info.presentationTimeUs : lastPtsUs;
                                    lastPtsUs = pts;
                                    encoder.queueInputBuffer(encIn, 0, encInBuf.position(), pts, 0);
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outIndex, false);
                    }
                }

                int encOutIndex = encoder.dequeueOutputBuffer(info, 2000);
                if (encOutIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        muxerVideoTrack = muxer.addTrack(encoder.getOutputFormat());
                        if (hasAudio && audioFormat != null) {
                            try {
                                muxerAudioTrack = muxer.addTrack(audioFormat);
                            } catch (Exception ignored) {
                                muxerAudioTrack = -1;
                            }
                        }
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (encOutIndex >= 0) {
                    ByteBuffer encOutBuf = encoder.getOutputBuffer(encOutIndex);
                    if (encOutBuf != null && info.size > 0 && muxerStarted && muxerVideoTrack >= 0) {
                        encOutBuf.position(info.offset);
                        encOutBuf.limit(info.offset + info.size);
                        muxer.writeSampleData(muxerVideoTrack, encOutBuf, info);
                        framesWritten++;
                    }
                    encoder.releaseOutputBuffer(encOutIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoderDone = true;
                    }
                }
            }

            if (muxerStarted && framesWritten > 0 && hasAudio && muxerAudioTrack >= 0) {
                ByteBuffer audioBuffer = ByteBuffer.allocate(262144);
                MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
                while (true) {
                    audioBuffer.clear();
                    int sampleSize = audioExtractor.readSampleData(audioBuffer, 0);
                    if (sampleSize < 0) break;
                    long aPts = audioExtractor.getSampleTime();
                    if (aPts < 0) continue;
                    audioInfo.offset = 0;
                    audioInfo.size = sampleSize;
                    audioInfo.presentationTimeUs = aPts;
                    audioInfo.flags = audioExtractor.getSampleFlags();
                    try {
                        muxer.writeSampleData(muxerAudioTrack, audioBuffer, audioInfo);
                    } catch (Exception ignored) {
                    }
                    audioExtractor.advance();
                }
            }

            if (muxerStarted && framesWritten > 0) {
                muxer.stop();
                return tempFile;
            }

            cleanupPartialFile(tempFile);
            return null;
        } catch (Exception ignored) {
            cleanupPartialFile(tempFile);
            return null;
        } finally {
            try { videoExtractor.release(); } catch (Exception ignored) {}
            try { audioExtractor.release(); } catch (Exception ignored) {}
            try { if (decoder != null) { decoder.stop(); decoder.release(); } } catch (Exception ignored) {}
            try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Exception ignored) {}
            try { if (muxer != null) { muxer.release(); } } catch (Exception ignored) {}
        }
    }

    private static boolean writeNormalizedFrame(
            ByteBuffer srcBuf,
            MediaCodec.BufferInfo info,
            MediaFormat format,
            ByteBuffer dstBuf,
            int dstW,
            int dstH) {
        try {
            int width = format.containsKey(MediaFormat.KEY_WIDTH) ? format.getInteger(MediaFormat.KEY_WIDTH) : dstW;
            int height = format.containsKey(MediaFormat.KEY_HEIGHT) ? format.getInteger(MediaFormat.KEY_HEIGHT) : dstH;
            int stride = format.containsKey(MediaFormat.KEY_STRIDE) ? format.getInteger(MediaFormat.KEY_STRIDE) : width;
            int sliceHeight = format.containsKey(MediaFormat.KEY_SLICE_HEIGHT) ? format.getInteger(MediaFormat.KEY_SLICE_HEIGHT) : height;
            int colorFormat = format.containsKey(MediaFormat.KEY_COLOR_FORMAT)
                    ? format.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                    : MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar;

            if (stride <= 0) stride = width;
            if (sliceHeight <= 0) sliceHeight = height;

            int outW = Math.min(width, dstW);
            int outH = Math.min(height, dstH);
            if (outW % 2 != 0) outW--;
            if (outH % 2 != 0) outH--;
            if (outW <= 0 || outH <= 0) return false;

            int ySize = outW * outH;
            int uvSize = ySize / 2;
            if (dstBuf.capacity() < ySize + uvSize) return false;

            byte[] yData = new byte[ySize];
            for (int row = 0; row < outH; row++) {
                int srcPos = info.offset + (row * stride);
                if (srcPos < 0 || srcPos + outW > srcBuf.limit()) return false;
                srcBuf.position(srcPos);
                srcBuf.get(yData, row * outW, outW);
            }

            byte[] uvData = new byte[uvSize];
            int chromaStart = info.offset + (stride * sliceHeight);
            int chromaRows = outH / 2;
            int halfW = outW / 2;

            if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) {
                int uPlaneStart = chromaStart;
                int vPlaneStart = chromaStart + ((stride / 2) * (sliceHeight / 2));
                for (int r = 0; r < chromaRows; r++) {
                    int uPos = uPlaneStart + (r * (stride / 2));
                    int vPos = vPlaneStart + (r * (stride / 2));
                    if (uPos < 0 || vPos < 0 || uPos + halfW > srcBuf.limit() || vPos + halfW > srcBuf.limit()) {
                        return false;
                    }
                    byte[] uRow = new byte[halfW];
                    byte[] vRow = new byte[halfW];
                    srcBuf.position(uPos);
                    srcBuf.get(uRow);
                    srcBuf.position(vPos);
                    srcBuf.get(vRow);
                    int dstOffset = r * outW;
                    for (int c = 0; c < halfW; c++) {
                        uvData[dstOffset + (c * 2)] = uRow[c];
                        uvData[dstOffset + (c * 2) + 1] = vRow[c];
                    }
                }
            } else {
                for (int r = 0; r < chromaRows; r++) {
                    int uvPos = chromaStart + (r * stride);
                    if (uvPos < 0 || uvPos + outW > srcBuf.limit()) return false;
                    srcBuf.position(uvPos);
                    srcBuf.get(uvData, r * outW, outW);
                }
            }

            dstBuf.put(yData);
            dstBuf.put(uvData);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void cleanupPartialFile(File file) {
        try {
            if (file != null && file.exists()) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        } catch (Exception ignored) {
        }
    }
}
