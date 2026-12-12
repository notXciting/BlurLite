package com.blurify.lite.detection;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.blurify.lite.core.NfRect;

import org.junit.Test;

public class DetectorsTest {

    @Test
    public void expandFaceRectCoversWholeFace() {
        // Tight ML Kit style box in the middle of the face.
        NfRect r = new NfRect(0.40f, 0.40f, 0.60f, 0.60f);
        NfRect e = Detectors.expandFaceRect(r);
        // Width 0.20 -> 0.212, height 0.20 -> 0.220, nudged down for the chin.
        // Contour rects already end at the chin, so margins stay very slim.
        assertEquals(0.212f, e.w(), 1e-4);
        assertEquals(0.220f, e.h(), 1e-4);
        assertEquals(0.50f, e.cx(), 1e-4);
        assertTrue(e.t < r.t); // small margin above (forehead covered)
        assertTrue(e.b > r.b); // larger margin below (chin covered)
        assertTrue(e.b - r.b > r.t - e.t); // extra coverage favouring the chin
    }

    @Test
    public void expandFaceRectClampsToImage() {
        NfRect r = new NfRect(0.0f, 0.0f, 0.15f, 0.18f);
        NfRect e = Detectors.expandFaceRect(r);
        assertTrue(e.l >= 0f && e.t >= 0f && e.r <= 1f && e.b <= 1f);
        assertTrue(e.isValid());
    }
}
