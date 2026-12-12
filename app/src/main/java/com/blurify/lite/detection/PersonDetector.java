package com.blurify.lite.detection;

import android.content.Context;
import android.graphics.Bitmap;

import com.blurify.lite.core.Models;
import com.blurify.lite.core.NfRect;
import com.google.mediapipe.framework.image.BitmapExtractor;
import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker;
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Whole-person detection for photos (original: NativePersonDetector +
 * MediaPipe PoseLandmarker with pose segmentation masks — dex evidence:
 * OUTPUT_POSE_SEGMENTATION_MASKS / POSE_SEGMENTATION_MASK). Each person
 * yields a segmentation mask (stored by the caller as a PNG, like the
 * original's blurize_mask_* files) plus its bounding box. The mask lets the
 * editor hide the silhouette instead of a rectangle, and the reveal-eraser
 * can paint parts back into view.
 *
 * Uses Google's public pose_landmarker_full.task model asset.
 */
public final class PersonDetector {
    private PoseLandmarker landmarker;
    private final Context appCtx;

    public PersonDetector(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
    }

    private PoseLandmarker landmarker() throws Exception {
        if (landmarker == null) {
            BaseOptions base = BaseOptions.builder()
                    .setModelAssetPath("models/pose_landmarker_full.task")
                    .build();
            PoseLandmarker.PoseLandmarkerOptions options =
                    PoseLandmarker.PoseLandmarkerOptions.builder()
                            .setBaseOptions(base)
                            .setNumPoses(5)
                            .setOutputSegmentationMasks(true)
                            .setMinPoseDetectionConfidence(0.5f)
                            .setMinPosePresenceConfidence(0.5f)
                            .setMinTrackingConfidence(0.5f)
                            .build();
            landmarker = PoseLandmarker.createFromOptions(appCtx, options);
        }
        return landmarker;
    }

    public List<Detectors.Det> detectPersons(Bitmap bmp) throws Exception {
        PoseLandmarkerResult result = landmarker().detect(
                new BitmapImageBuilder(bmp).build());
        List<Detectors.Det> out = new ArrayList<>();
        List<MPImage> masks = result.segmentationMasks().isPresent()
                ? result.segmentationMasks().get() : Collections.<MPImage>emptyList();
        for (int i = 0; i < result.landmarks().size(); i++) {
            Bitmap mask = null;
            NfRect rect = null;
            float conf = 1f;
            if (i < masks.size()) {
                try {
                    mask = maskToBitmap(masks.get(i));
                } catch (Exception ignored) {
                    mask = null;
                }
            }
            if (mask != null) {
                rect = maskBounds(mask);
                if (rect == null || !rect.isValid()) {
                    mask.recycle();
                    mask = null;
                }
            }
            if (rect == null) {
                rect = landmarksBounds(result.landmarks().get(i));
            }
            if (rect == null || !rect.isValid()) {
                if (mask != null) mask.recycle();
                continue;
            }
            Detectors.Det d = new Detectors.Det();
            d.kind = Models.Kind.PERSON;
            d.rect = rect;
            d.confidence = conf;
            d.mask = mask;
            out.add(d);
        }
        return out;
    }

    /** Segmentation mask -> ARGB bitmap, white RGB + alpha=value.
     *  BitmapExtractor may yield ALPHA_8 (value in alpha) or a grayscale
     *  ARGB bitmap (value in RGB); normalize both to alpha carries value,
     *  which is what Effects' DST_IN compositing and PNG storage expect. */
    static Bitmap maskToBitmap(MPImage mask) {
        Bitmap raw = BitmapExtractor.extract(mask);
        if (raw == null) return null;
        int w = raw.getWidth(), h = raw.getHeight();
        int[] px = new int[w * h];
        raw.getPixels(px, 0, w, 0, 0, w, h);
        boolean alphaVaries = false;
        for (int p : px) {
            if (((p >>> 24) & 0xFF) != 0xFF) { alphaVaries = true; break; }
        }
        boolean useAlpha = raw.getConfig() == Bitmap.Config.ALPHA_8 || alphaVaries;
        int[] outPx = new int[px.length];
        for (int i = 0; i < px.length; i++) {
            int v = useAlpha ? ((px[i] >>> 24) & 0xFF) : ((px[i] >> 16) & 0xFF);
            outPx[i] = (v << 24) | 0x00FFFFFF;
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        if (!out.isMutable()) {
            Bitmap mutable = out.copy(Bitmap.Config.ARGB_8888, true);
            out.recycle();
            out = mutable != null ? mutable : out;
        }
        out.setPixels(outPx, 0, w, 0, 0, w, h);
        raw.recycle();
        return out;
    }

    static NfRect maskBounds(Bitmap mask) {
        int w = mask.getWidth(), h = mask.getHeight();
        int[] px = new int[w * h];
        mask.getPixels(px, 0, w, 0, 0, w, h);
        int minX = w, minY = h, maxX = -1, maxY = -1;
        long alphaSum = 0;
        int counted = 0;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int a = (px[row + x] >>> 24) & 0xFF;
                if (a > 24) {
                    if (x < minX) minX = x;
                    if (y < minY) minY = y;
                    if (x > maxX) maxX = x;
                    if (y > maxY) maxY = y;
                    alphaSum += a; counted++;
                }
            }
        }
        if (maxX < 0 || counted == 0) return null;
        NfRect r = new NfRect(minX / (float) w, minY / (float) h,
                (maxX + 1) / (float) w, (maxY + 1) / (float) h);
        r.clamp01();
        return r;
    }

    static NfRect landmarksBounds(List<com.google.mediapipe.tasks.components.containers.NormalizedLandmark> landmarks) {
        float minX = 2, minY = 2, maxX = -1, maxY = -1;
        for (int i = 0; i < landmarks.size(); i++) {
            // Skip face/hand detail landmarks; body silhouette from torso+limbs.
            if (i >= 33) break;
            // indices 0..32 are enough (face center, shoulders, arms, hips, legs)
            com.google.mediapipe.tasks.components.containers.NormalizedLandmark lm = landmarks.get(i);
            float x = lm.x(), y = lm.y();
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
        }
        if (maxX < 0) return null;
        NfRect r = new NfRect(minX, minY, maxX, maxY).expanded(0.08f);
        r.clamp01();
        return r.isValid() ? r : null;
    }

    public void close() {
        if (landmarker != null) {
            try { landmarker.close(); } catch (Exception ignored) {}
            landmarker = null;
        }
    }
}
