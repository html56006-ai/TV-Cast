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

    public static File transcodeToLiteMp4(Context context, Uri sourceUri) {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        File outFile = null;

        try {
            extractor.setDataSource(context, sourceUri, null);
            int videoTrackIndex = -1;
            MediaFormat inputFormat = null;

            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrackIndex = i;
                    inputFormat = format;
                    break;
                }
            }

            if (videoTrackIndex < 0 || inputFormat == null) {
                return null;
            }

            extractor.selectTrack(videoTrackIndex);
            String inputMime = inputFormat.getString(MediaFormat.KEY_MIME);
            int srcWidth = inputFormat.getInteger(MediaFormat.KEY_WIDTH);
            int srcHeight = inputFormat.getInteger(MediaFormat.KEY_HEIGHT);

            int maxDim = Math.max(srcWidth, srcHeight);
            float scale = maxDim > 720 ? (720f / maxDim) : 1.0f;

            int targetWidth = Math.round(srcWidth * scale);
            int targetHeight = Math.round(srcHeight * scale);
            if (targetWidth % 2 != 0) targetWidth--;
            if (targetHeight % 2 != 0) targetHeight--;
            if (targetWidth < 2) targetWidth = 640;
            if (targetHeight < 2) targetHeight = 360;

            int pixelCount = targetWidth * targetHeight;
            int targetBitrate = pixelCount > 500000 ? 1800000 : 1200000;

            MediaFormat outputFormat = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, targetWidth, targetHeight);
            outputFormat.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            outputFormat.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate);
            outputFormat.setInteger(MediaFormat.KEY_FRAME_RATE, 24);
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
            outFile = new File(cacheDir, "lite_" + System.currentTimeMillis() + ".mp4");
            muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int muxerTrackIndex = -1;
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
                                    boolean copiedColor = copyAlignedFrame(
                                            decodedFrame, info, decOutFormat, encBuf, targetWidth, targetHeight);
                                    if (!copiedColor) {
                                        int copySize = Math.min(encBuf.remaining(), decodedFrame.remaining());
                                        ByteBuffer dup = decodedFrame.duplicate();
                                        dup.limit(dup.position() + copySize);
                                        encBuf.put(dup);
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
                        muxerTrackIndex = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (encOutIndex >= 0) {
                    ByteBuffer encodedData = encoder.getOutputBuffer(encOutIndex);
                    if (encodedData != null && info.size > 0 && muxerStarted && muxerTrackIndex >= 0) {
                        encodedData.position(info.offset);
                        encodedData.limit(info.offset + info.size);
                        muxer.writeSampleData(muxerTrackIndex, encodedData, info);
                    }
                    encoder.releaseOutputBuffer(encOutIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoderDone = true;
                    }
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
            try { if (decoder != null) { decoder.stop(); decoder.release(); } } catch (Exception ignored) {}
            try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Exception ignored) {}
            try { if (muxer != null) { muxer.release(); } } catch (Exception ignored) {}
        }
    }

    private static boolean copyAlignedFrame(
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

            if (stride <= 0) stride = width;
            if (sliceHeight <= 0) sliceHeight = height;

            int ySize = stride * sliceHeight;
            int uvSize = (stride * sliceHeight) / 2;
            if (info.offset + ySize + uvSize > srcBuf.limit()) {
                return false;
            }

            int outW = Math.min(width, dstW);
            int outH = Math.min(height, dstH);
            if (outW % 2 != 0) outW--;
            if (outH % 2 != 0) outH--;
            if (outW <= 0 || outH <= 0) return false;

            int required = (outW * outH * 3) / 2;
            if (dstBuf.capacity() < required) return false;

            byte[] yPlane = new byte[outW * outH];
            for (int row = 0; row < outH; row++) {
                int srcPos = info.offset + (row * stride);
                srcBuf.position(srcPos);
                srcBuf.get(yPlane, row * outW, outW);
            }

            byte[] uvPlane = new byte[(outW * outH) / 2];
            int chromaStart = info.offset + ySize;
            int chromaRows = outH / 2;
            for (int r = 0; r < chromaRows; r++) {
                int srcPos = chromaStart + (r * stride);
                if (srcPos + outW <= srcBuf.limit()) {
                    srcBuf.position(srcPos);
                    srcBuf.get(uvPlane, r * outW, outW);
                }
            }

            dstBuf.put(yPlane);
            dstBuf.put(uvPlane);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
