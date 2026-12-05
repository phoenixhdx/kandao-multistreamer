package com.kandao.multistreamer;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Genera un snapshot JPEG estándar (image/jpeg) a partir de un keyframe H.264 (SPS/PPS + IDR)
 * bajo demanda usando MediaCodec decoder + YuvImage, sin agregar Surfaces extra a la cámara.
 */
public class SnapshotGenerator {

    public static byte[] decodeH264KeyframeToJpeg(byte[] codecConfig, byte[] keyframe, int width, int height) {
        if (codecConfig == null || keyframe == null) return null;
        MediaCodec decoder = null;
        try {
            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(codecConfig));

            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            decoder.configure(format, null, null, 0);
            decoder.start();

            // 1) Inyectar CSD (SPS/PPS)
            int inIdx = decoder.dequeueInputBuffer(50000);
            if (inIdx >= 0) {
                ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                if (inBuf != null) {
                    inBuf.clear();
                    inBuf.put(codecConfig);
                    decoder.queueInputBuffer(inIdx, 0, codecConfig.length, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                }
            }

            // 2) Inyectar Keyframe (IDR) + EOS
            inIdx = decoder.dequeueInputBuffer(50000);
            if (inIdx >= 0) {
                ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                if (inBuf != null) {
                    inBuf.clear();
                    inBuf.put(keyframe);
                    decoder.queueInputBuffer(inIdx, 0, keyframe.length, 33333, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
            }

            // 3) Esperar frame decodificado
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long deadline = System.currentTimeMillis() + 1500;
            while (System.currentTimeMillis() < deadline) {
                int outIdx = decoder.dequeueOutputBuffer(info, 50000);
                if (outIdx >= 0) {
                    Image img = decoder.getOutputImage(outIdx);
                    byte[] jpeg = null;
                    if (img != null) {
                        jpeg = yuv420ImageToJpeg(img, 85);
                        img.close();
                    }
                    decoder.releaseOutputBuffer(outIdx, false);
                    if (jpeg != null) return jpeg;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (decoder != null) {
                try { decoder.stop(); } catch (Exception ignored) {}
                try { decoder.release(); } catch (Exception ignored) {}
            }
        }
        return null;
    }

    private static byte[] yuv420ImageToJpeg(Image image, int quality) {
        int width = image.getWidth();
        int height = image.getHeight();
        byte[] nv21 = yuv420888ToNv21(image);
        if (nv21 == null) return null;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        YuvImage yuvImage = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
        yuvImage.compressToJpeg(new Rect(0, 0, width, height), quality, baos);
        return baos.toByteArray();
    }

    private static byte[] yuv420888ToNv21(Image image) {
        int width = image.getWidth();
        int height = image.getHeight();
        int ySize = width * height;
        int uvSize = width * height / 2;
        byte[] nv21 = new byte[ySize + uvSize];

        Image.Plane[] planes = image.getPlanes();
        if (planes.length < 3) return null;

        // Plano Y (copia por filas cuando yPixelStride == 1)
        ByteBuffer yBuf = planes[0].getBuffer();
        int yRowStride = planes[0].getRowStride();
        int yPixelStride = planes[0].getPixelStride();
        int pos = 0;
        if (yPixelStride == 1 && yRowStride == width) {
            yBuf.get(nv21, 0, ySize);
            pos = ySize;
        } else if (yPixelStride == 1) {
            for (int r = 0; r < height; r++) {
                yBuf.position(r * yRowStride);
                yBuf.get(nv21, pos, width);
                pos += width;
            }
        } else {
            byte[] row = new byte[yRowStride];
            for (int r = 0; r < height; r++) {
                int len = Math.min(yRowStride, yBuf.remaining());
                yBuf.get(row, 0, len);
                for (int c = 0; c < width; c++) {
                    nv21[pos++] = row[c * yPixelStride];
                }
            }
        }

        // Planos V y U -> intercalados VU (NV21)
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();
        int uvRowStride = planes[1].getRowStride();
        int uvPixelStride = planes[1].getPixelStride();
        int chromaHeight = height / 2;
        int chromaWidth = width / 2;

        byte[] uRow = new byte[uvRowStride];
        byte[] vRow = new byte[planes[2].getRowStride()];
        for (int r = 0; r < chromaHeight; r++) {
            int uLen = Math.min(uRow.length, uBuf.remaining());
            int vLen = Math.min(vRow.length, vBuf.remaining());
            uBuf.get(uRow, 0, uLen);
            vBuf.get(vRow, 0, vLen);
            for (int c = 0; c < chromaWidth; c++) {
                int idx = c * uvPixelStride;
                nv21[pos++] = idx < vLen ? vRow[idx] : (byte) 128;
                nv21[pos++] = idx < uLen ? uRow[idx] : (byte) 128;
            }
        }
        return nv21;
    }
}
