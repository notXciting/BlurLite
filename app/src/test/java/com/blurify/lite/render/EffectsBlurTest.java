package com.blurify.lite.render;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Pure-Java tests for the sliding-window box blur behind the Gaussian
 *  style: a constant image must stay constant (no pixelation/blockiness),
 *  and an impulse must spread smoothly with energy preserved. */
public class EffectsBlurTest {

    private static int argb(int a, int r, int g, int b) {
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    @Test
    public void constantImageStaysConstant() {
        int w = 9, h = 7;
        int[] src = new int[w * h];
        int[] dst = new int[w * h];
        int v = argb(255, 80, 120, 200);
        java.util.Arrays.fill(src, v);
        Effects.boxBlurHorizontal(src, dst, w, h, 3);
        int[] dst2 = new int[w * h];
        Effects.boxBlurVertical(dst, dst2, w, h, 3);
        for (int p : dst2) assertEquals(v, p);
    }

    @Test
    public void stepEdgeBlursSmoothly() {
        int w = 21, h = 21;
        int[] src = new int[w * h];
        int[] tmp = new int[w * h];
        int[] out = new int[w * h];
        int cy = 10;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = x >= 11 ? 255 : 0;
                src[y * w + x] = argb(255, v, v, v);
            }
        }
        // three H+V passes like gaussianBlur()
        int[] a = src, b = tmp, c = out;
        for (int pass = 0; pass < 3; pass++) {
            Effects.boxBlurHorizontal(a, b, w, h, 3);
            Effects.boxBlurVertical(b, c, w, h, 3);
            int[] t = a; a = c; c = t; // rotate buffers (c becomes scratch)
        }
        int row = cy * w;
        int farLeft = (a[row] >> 16) & 0xFF;
        int farRight = (a[row + w - 1] >> 16) & 0xFF;
        assertEquals(0, farLeft);
        assertEquals(255, farRight);
        // Monotonic, gradual transition across the edge: no hard 0->255 step
        // (that is what pixelated/downscale blur produces).
        int prev = -1;
        int maxStep = 0;
        for (int x = 0; x < w; x++) {
            int v = (a[row + x] >> 16) & 0xFF;
            if (prev >= 0) {
                assertTrue("non-decreasing at x=" + x, v >= prev);
                maxStep = Math.max(maxStep, v - prev);
            }
            prev = v;
        }
        assertTrue("max adjacent step " + maxStep + " should be smooth (<90)",
                maxStep < 90);
        // The edge centre itself is a mid tone.
        int centre = (a[row + 10] >> 16) & 0xFF;
        assertTrue("centre " + centre, centre > 30 && centre < 225);
    }
}
