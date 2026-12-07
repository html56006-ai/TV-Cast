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

    public static final String PROFILE_LITE_MP4 = "lite";
    public static final String PROFILE_COMPAT_480 = "compat480";
    public static final String PROFILE_AVI_COMPAT = "avi_compat";

    public static File transcodeToLiteMp4(Context context, Uri sourceUri) {
        return transcodeWithProfile(context, sourceUri, PROFILE_LITE_MP4);
    }

    public static File transcodeWithProfile(Context context, Uri sourceUri, String profile) {
        MediaExtractor extractor = new MediaExtractor();
        MediaExtractor audioExtractor = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        File outFile = null;

        try {
            extractor.setDataSource(context, sourceUri, null);
            int videoTrackIndex = -1;
            int audioTrackIndex = -1;
            MediaFormat inputFormat = null;
            MediaFormat audioFormat = null;

            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (videoTrackIndex < 0 && mime.startsWith("video/")) {
                    videoTrackIndex = i;
                    inputFormat = format;
                } else if (audioTrackIndex < 0 && mime.startsWith("audio/")) {
                    audioTrackIndex = i;
                    audioFormat = format;
                }
            }

            if (videoTrackIndex < 0 || inputFormat == null) {
                return null;
            }

            extractor.selectTrack(videoTrackIndex);
            String inputMime = inputFormat.getString(MediaFormat.KEY_MIME);
            int srcWidth = inputFormat.getInteger(MediaFormat.KEY_WIDTH);
            int srcHeight = inputFormat.getInteger(MediaFormat.KEY_HEIGHT);
            int rotation = inputFormat.containsKey(MediaFormat.KEY_ROTATION)
                    ? inputFormat.getInteger(MediaFormat.KEY_ROTATION) : 0;

            boolean isCompat = PROFILE_COMPAT_480.equals(profile) || PROFILE_AVI_COMPAT.equals(profile);
            boolean isAviProfile = PROFILE_AVI_COMPAT.equals(profile);

            int maxAllowedDim = isAviProfile ? 480 : (isCompat ? 540 : 720);
            int maxDim = Math.max(srcWidth, srcHeight);
            float scale = maxDim > maxAllowedDim ? ((float) maxAllowedDim / maxDim) : 1.0f;

            int targetWidth = Math.round(srcWidth * scale);
            int targetHeight = Math.round(srcHeight * scale);
            if (targetWidth % 2 != 0) targetWidth--;
            if (targetHeight % 2 != 0) targetHeight--;
            if (targetWidth < 2) targetWidth = 480;
            if (targetHeight < 2) targetHeight = 360;

            int targetBitrate = isAviProfile ? 850000 : (isCompat ? 1100000 : 1600000);
            int targetFps = isAviProfile ? 20 : 24;

            MediaFormat outputFormat = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, targetWidth, targetHeight);
            outputFormat.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar);
            outputFormat.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate);
            outputFormat.setInteger(MediaFormat.KEY_FRAME_RATE, targetFps);
            outputFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(outputFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            decoder = MediaCodec.createDecoderByType(inputMime);
            decoder.configure(inputFormat, null, null, 0);
            decoder.start();

            File cacheDir = new File(context.getCacheDir(), "lite_cast");
            if (!cacheDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                cacheDir.mkdirs();
            }
            outFile = new File(cacheDir, profile + "_" + System.currentTimeMillis() + ".mp4");
            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270) {
                muxer.setOrientationHint(rotation);
            }

            boolean hasAudio = false;
            int muxerAudioTrack = -1;
            if (audioTrackIndex >= 0 && audioFormat != null) {
                audioExtractor.setDataSource(context, sourceUri, null);
                audioExtractor.selectTrack(audioTrackIndex);
                hasAudio = true;
            }

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int muxerVideoTrack = -1;
            boolean muxerStarted = false;
            boolean inputDone = false;
            boolean decoderDone = false;
            boolean encoderDone = false;

            while (!encoderDone) {
                if (!inputDone) {
                    int inIndex = decoder.dequeueInputBuffer(10000);
                    if (inIndex >= 0) {
                        ByteBuffer inputBuffer = decoder.getInputBuffer(inIndex);
                        int sampleSize = inputBuffer != null ? extractor.readSampleData(inputBuffer, 0) : -1;
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long presentationTimeUs = extractor.getSampleTime();
                            decoder.queueInputBuffer(inIndex, 0, sampleSize, presentationTimeUs, 0);
                            extractor.advance();
                        }
                    }
                }

                if (!decoderDone) {
                    int outIndex = decoder.dequeueOutputBuffer(info, 10000);
                    if (outIndex >= 0) {
                        ByteBuffer decodedFrame = decoder.getOutputBuffer(outIndex);
                        MediaFormat decOutFormat = decoder.getOutputFormat(outIndex);

                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            int encIn = encoder.dequeueInputBuffer(10000);
                            if (encIn >= 0) {
                                encoder.queueInputBuffer(encIn, 0, 0, info.presentationTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            }
                            decoderDone = true;
                        } else if (decodedFrame != null && info.size > 0) {
                            int encIn = encoder.dequeueInputBuffer(10000);
                            if (encIn >= 0) {
                                ByteBuffer encBuf = encoder.getInputBuffer(encIn);
                                if (encBuf != null) {
                                    encBuf.clear();
                                    boolean copiedColor = copyColorSafeFrame(
                                            decodedFrame, info, decOutFormat, encBuf, targetWidth, targetHeight);
                                    if (!copiedColor) {
                                        if (outFile.exists()) {
                                            //noinspection ResultOfMethodCallIgnored
                                            outFile.delete();
                                        }
                                        return null;
                                    }
                                    encoder.queueInputBuffer(encIn, 0, encBuf.position(), info.presentationTimeUs, 0);
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outIndex, false);
                    }
                }

                int encOutIndex = encoder.dequeueOutputBuffer(info, 10000);
                if (encOutIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        muxerVideoTrack = muxer.addTrack(encoder.getOutputFormat());
                        if (hasAudio && audioFormat != null) {
                            muxerAudioTrack = muxer.addTrack(audioFormat);
                        }
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (encOutIndex >= 0) {
                    ByteBuffer encodedData = encoder.getOutputBuffer(encOutIndex);
                    if (encodedData != null && info.size > 0 && muxerStarted && muxerVideoTrack >= 0) {
                        encodedData.position(info.offset);
                        encodedData.limit(info.offset + info.size);
                        muxer.writeSampleData(muxerVideoTrack, encodedData, info);
                    }
                    encoder.releaseOutputBuffer(encOutIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoderDone = true;
                    }
                }
            }

            if (muxerStarted && hasAudio && muxerAudioTrack >= 0) {
                ByteBuffer audioBuf = ByteBuffer.allocate(262144);
                MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
                while (true) {
                    audioBuf.clear();
                    int sampleSize = audioExtractor.readSampleData(audioBuf, 0);
                    if (sampleSize < 0) break;
                    audioInfo.offset = 0;
                    audioInfo.size = sampleSize;
                    audioInfo.presentationTimeUs = audioExtractor.getSampleTime();
                    audioInfo.flags = audioExtractor.getSampleFlags();
                    muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo);
                    audioExtractor.advance();
                }
            }

            if (muxerStarted) {
                muxer.stop();
            }
            return outFile;
        } catch (Exception ignored) {
            if (outFile != null && outFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                outFile.delete();
            }
            return null;
        } finally {
            try { extractor.release(); } catch (Exception ignored) {}
            try { audioExtractor.release(); } catch (Exception ignored) {}
            try { if (decoder != null) { decoder.stop(); decoder.release(); } } catch (Exception ignored) {}
            try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Exception ignored) {}
            try { if (muxer != null) { muxer.release(); } } catch (Exception ignored) {}
        }
    }

    private static boolean copyColorSafeFrame(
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

            int yPlaneSize = outW * outH;
            int uvPlaneSize = yPlaneSize / 2;
            if (dstBuf.capacity() < yPlaneSize + uvPlaneSize) return false;

            byte[] yOut = new byte[yPlaneSize];
            for (int row = 0; row < outH; row++) {
                int srcPos = info.offset + (row * stride);
                if (srcPos + outW > srcBuf.limit()) return false;
                srcBuf.position(srcPos);
                srcBuf.get(yOut, row * outW, outW);
            }

            byte[] uvOut = new byte[uvPlaneSize];
            int chromaBase = info.offset + (stride * sliceHeight);
            int chromaRows = outH / 2;
            int halfW = outW / 2;

            boolean isPlanar420 = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar;
            if (isPlanar420) {
                int uStart = chromaBase;
                int vStart = chromaBase + ((stride / 2) * (sliceHeight / 2));
                for (int r = 0; r < chromaRows; r++) {
                    int uRowPos = uStart + (r * (stride / 2));
                    int vRowPos = vStart + (r * (stride / 2));
                    if (uRowPos + halfW > srcBuf.limit() || vRowPos + halfW > srcBuf.limit()) return false;
                    byte[] uRow = new byte[halfW];
                    byte[] vRow = new byte[halfW];
                    srcBuf.position(uRowPos);
                    srcBuf.get(uRow);
                    srcBuf.position(vRowPos);
                    srcBuf.get(vRow);
                    int dstRowOffset = r * outW;
                    for (int c = 0; c < halfW; c++) {
                        uvOut[dstRowOffset + (c * 2)] = uRow[c];
                        uvOut[dstRowOffset + (c * 2) + 1] = vRow[c];
                    }
                }
            } else {
                for (int r = 0; r < chromaRows; r++) {
                    int srcPos = chromaBase + (r * stride);
                    if (srcPos + outW > srcBuf.limit()) return false;
                    srcBuf.position(srcPos);
                    srcBuf.get(uvOut, r * outW, outW);
                }
            }

            dstBuf.put(yOut);
            dstBuf.put(uvOut);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
