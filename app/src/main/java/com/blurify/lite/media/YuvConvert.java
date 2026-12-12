package com.blurify.lite.media;

import android.graphics.Bitmap;
import android.media.Image;

import java.nio.ByteBuffer;

/** Conversions between Bitmap (ARGB) and the YUV420 planar/semi-planar
 *  buffers MediaCodec speaks. BT.601 limited range, matching what Android
 *  encoders/decoders use by default. */
public final class YuvConvert {
    private YuvConvert() {}

    /** ARGB bitmap -> NV12 (Y plane, then interleaved UV). out must hold w*h*3/2. */
    public static void bitmapToNV12(Bitmap bmp, byte[] out, int w, int h) {
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        int ySize = w * h;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int c = px[row + x];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                int yy = (66 * r + 129 * g + 25 * b + 128 >> 8) + 16;
                out[row + x] = (byte) clamp(yy);
            }
        }
        int uvIndex = ySize;
        for (int y = 0; y < h; y += 2) {
            int row = y * w;
            int row2 = Math.min(h - 1, y + 1) * w;
            for (int x = 0; x < w; x += 2) {
                int x2 = Math.min(w - 1, x + 1);
                int c00 = px[row + x], c01 = px[row + x2];
                int c10 = px[row2 + x], c11 = px[row2 + x2];
                int r = (((c00 >> 16) & 0xFF) + ((c01 >> 16) & 0xFF) + ((c10 >> 16) & 0xFF) + ((c11 >> 16) & 0xFF)) >> 2;
                int g = (((c00 >> 8) & 0xFF) + ((c01 >> 8) & 0xFF) + ((c10 >> 8) & 0xFF) + ((c11 >> 8) & 0xFF)) >> 2;
                int b = ((c00 & 0xFF) + (c01 & 0xFF) + (c10 & 0xFF) + (c11 & 0xFF)) >> 2;
                int u = ((-38 * r - 74 * g + 112 * b + 128 >> 8) + 128);
                int v = ((112 * r - 94 * g - 18 * b + 128 >> 8) + 128);
                out[uvIndex++] = (byte) clamp(u);
                out[uvIndex++] = (byte) clamp(v);
            }
        }
    }


    /** ARGB bitmap -> YUV420 planar (Y, U, V planes). out must hold w*h*3/2. */
    public static void bitmapToYUV420Planar(Bitmap bmp, byte[] out, int w, int h) {
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        int ySize = w * h;
        int cw = (w + 1) / 2, ch = (h + 1) / 2;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int c = px[row + x];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                int yy = (66 * r + 129 * g + 25 * b + 128 >> 8) + 16;
                out[row + x] = (byte) clamp(yy);
            }
        }
        int uBase = ySize, vBase = ySize + cw * ch;
        for (int y = 0; y < h; y += 2) {
            int row = y * w;
            int row2 = Math.min(h - 1, y + 1) * w;
            for (int x = 0; x < w; x += 2) {
                int x2 = Math.min(w - 1, x + 1);
                int c00 = px[row + x], c01 = px[row + x2];
                int c10 = px[row2 + x], c11 = px[row2 + x2];
                int r = (((c00 >> 16) & 0xFF) + ((c01 >> 16) & 0xFF) + ((c10 >> 16) & 0xFF) + ((c11 >> 16) & 0xFF)) >> 2;
                int g = (((c00 >> 8) & 0xFF) + ((c01 >> 8) & 0xFF) + ((c10 >> 8) & 0xFF) + ((c11 >> 8) & 0xFF)) >> 2;
                int b = ((c00 & 0xFF) + (c01 & 0xFF) + (c10 & 0xFF) + (c11 & 0xFF)) >> 2;
                int u = ((-38 * r - 74 * g + 112 * b + 128 >> 8) + 128);
                int v = ((112 * r - 94 * g - 18 * b + 128 >> 8) + 128);
                int ci = (y / 2) * cw + (x / 2);
                out[uBase + ci] = (byte) clamp(u);
                out[vBase + ci] = (byte) clamp(v);
            }
        }
    }

    /** Decoded YUV_420_888 image -> ARGB bitmap. */
    public static Bitmap imageToBitmap(Image img) {
        int w = img.getWidth(), h = img.getHeight();
        Image.Plane yPlane = img.getPlanes()[0];
        Image.Plane uPlane = img.getPlanes()[1];
        Image.Plane vPlane = img.getPlanes()[2];
        int[] px = new int[w * h];
        ByteBuffer yBuf = yPlane.getBuffer();
        ByteBuffer uBuf = uPlane.getBuffer();
        ByteBuffer vBuf = vPlane.getBuffer();
        int yStride = yPlane.getRowStride();
        int uStride = uPlane.getRowStride(), uPix = uPlane.getPixelStride();
        int vStride = vPlane.getRowStride(), vPix = vPlane.getPixelStride();
        for (int y = 0; y < h; y++) {
            int yRow = y * yStride;
            int uvRowU = (y >> 1) * uStride;
            int uvRowV = (y >> 1) * vStride;
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int yy = (yBuf.get(yRow + x) & 0xFF) - 16;
                int uu = (uBuf.get(uvRowU + (x >> 1) * uPix) & 0xFF) - 128;
                int vv = (vBuf.get(uvRowV + (x >> 1) * vPix) & 0xFF) - 128;
                int r = clamp((298 * yy + 409 * vv + 128) >> 8);
                int g = clamp((298 * yy - 100 * uu - 208 * vv + 128) >> 8);
                int b = clamp((298 * yy + 516 * uu + 128) >> 8);
                px[row + x] = (0xFF << 24) | (r << 16) | (g << 8) | b;
            }
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        if (!bmp.isMutable()) {
            Bitmap mutable = bmp.copy(Bitmap.Config.ARGB_8888, true);
            bmp.recycle();
            bmp = mutable != null ? mutable : bmp;
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h);
        return bmp;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }
}
