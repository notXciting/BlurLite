package com.blurify.lite.detection;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class FaceVerifierTest {

    private static float[] p(float x, float y) {
        return new float[]{x, y};
    }

    @Test
    public void frontalFaceLayoutIsPlausible() {
        assertTrue(FaceVerifier.plausibleLayout(
                p(0.32f, 0.38f), p(0.68f, 0.38f), p(0.50f, 0.56f),
                p(0.36f, 0.72f), p(0.64f, 0.72f), p(0.50f, 0.76f)));
    }

    @Test
    public void profileFaceWithOneEyeIsPlausible() {
        assertTrue(FaceVerifier.plausibleLayout(
                p(0.38f, 0.38f), null, p(0.48f, 0.55f),
                p(0.45f, 0.72f), null, p(0.55f, 0.76f)));
    }

    @Test
    public void noseAndMouthWithoutEyesIsPlausible() {
        assertTrue(FaceVerifier.plausibleLayout(
                null, null, p(0.50f, 0.55f),
                p(0.38f, 0.71f), p(0.62f, 0.71f), null));
    }

    @Test
    public void upsideDownLandmarksAreRejected() {
        // A hand false positive often lands eyes low and mouth high.
        assertFalse(FaceVerifier.plausibleLayout(
                p(0.32f, 0.62f), p(0.68f, 0.62f), p(0.50f, 0.45f),
                p(0.36f, 0.30f), p(0.64f, 0.30f), p(0.50f, 0.26f)));
    }

    @Test
    public void mouthAboveNoseIsRejected() {
        assertFalse(FaceVerifier.plausibleLayout(
                p(0.32f, 0.30f), p(0.68f, 0.30f), p(0.50f, 0.58f),
                p(0.36f, 0.42f), p(0.64f, 0.42f), p(0.50f, 0.44f)));
    }

    @Test
    public void eyesTooCloseTogetherAreRejected() {
        assertFalse(FaceVerifier.plausibleLayout(
                p(0.48f, 0.38f), p(0.52f, 0.38f), p(0.50f, 0.56f),
                p(0.40f, 0.72f), p(0.60f, 0.72f), null));
    }

    @Test
    public void oneLandmarkGroupIsNotEnough() {
        assertFalse(FaceVerifier.plausibleLayout(
                p(0.32f, 0.38f), p(0.68f, 0.38f), null, null, null, null));
        assertFalse(FaceVerifier.plausibleLayout(
                null, null, null, p(0.36f, 0.72f), p(0.64f, 0.72f), null));
    }

    @Test
    public void landmarksFarOutsideFaceAreRejected() {
        assertFalse(FaceVerifier.plausibleLayout(
                p(0.32f, -0.40f), p(0.68f, 0.38f), p(0.50f, 0.56f),
                p(0.36f, 0.72f), p(0.64f, 0.72f), null));
    }

    @Test
    public void mouthWiderThanEyeSpanIsRejected() {
        assertFalse(FaceVerifier.plausibleLayout(
                p(0.40f, 0.38f), p(0.60f, 0.38f), p(0.50f, 0.56f),
                p(0.05f, 0.72f), p(0.95f, 0.72f), null));
    }

    @Test
    public void offsetMouthIsRejectedOnFrontalFace() {
        assertFalse(FaceVerifier.plausibleLayout(
                p(0.40f, 0.38f), p(0.60f, 0.38f), p(0.50f, 0.56f),
                p(0.85f, 0.72f), p(0.92f, 0.72f), null));
    }

    @Test
    public void sameFaceMergesClippedTileBox() {
        // Full face box and a tile-edge box mostly inside it.
        assertTrue(Detectors.sameFace(
                new com.blurify.lite.core.NfRect(0.30f, 0.20f, 0.50f, 0.50f),
                new com.blurify.lite.core.NfRect(0.30f, 0.20f, 0.44f, 0.50f)));
    }

    @Test
    public void sameFaceKeepsNeighbouringPeople() {
        assertFalse(Detectors.sameFace(
                new com.blurify.lite.core.NfRect(0.30f, 0.20f, 0.42f, 0.45f),
                new com.blurify.lite.core.NfRect(0.44f, 0.20f, 0.56f, 0.45f)));
    }
}
