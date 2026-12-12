package com.blurify.lite.detection;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.util.Log;

import com.blurify.lite.core.NfRect;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.Face;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;
import com.google.mlkit.vision.face.FaceLandmark;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Second opinion for large precise-mode face candidates.
 *
 * ML Kit occasionally reads a thumbs-up hand (fist + thumb) as a face. A
 * confident false positive tends to survive every tiled pass, so counting
 * passes does not separate it from a real face. Instead we crop the candidate
 * at two paddings and ask ML Kit again, this time with landmarks enabled.
 * A real face yields an eye/nose/mouth layout in the expected order; a hand
 * usually yields no face or landmarks in implausible places.
 *
 * The filter is deliberately conservative: only large candidates that do not
 * touch the frame edge are checked. Small and partial faces keep the old
 * behaviour, so precise mode never loses the marginal faces it was built for.
 */
final class FaceVerifier {
    private static final String TAG = "BlurLiteScan";
    private static final float MIN_CHECK_SIZE = 0.05f; // fraction of long side
    private static final float UNCLEAR_KEEP_SIZE = 0.10f;

    private FaceVerifier() {}

    static List<Detectors.Det> filter(Bitmap bmp, List<Detectors.Det> dets) {
        List<Detectors.Det> kept = new ArrayList<>(dets.size());
        FaceDetector detector = null;
        try {
            for (Detectors.Det d : dets) {
                if (!needsCheck(d.rect)) {
                    kept.add(d);
                    continue;
                }
                if (detector == null) detector = newDetector();
                int tight = check(bmp, d.rect, 0.18f, detector);
                if (tight == Verdict.FACE_OK) {
                    kept.add(d);
                    continue;
                }
                int wide = check(bmp, d.rect, 0.60f, detector);
                if (wide == Verdict.FACE_OK) {
                    kept.add(d);
                    continue;
                }
                // A big, clear face should produce landmarks; if the model
                // cannot place any, that is itself evidence of a look-alike.
                // Smaller candidates get the benefit of the doubt because
                // the landmark model is less reliable on soft faces.
                boolean small = Math.max(d.rect.w(), d.rect.h()) < UNCLEAR_KEEP_SIZE;
                boolean unclear = tight == Verdict.UNCLEAR || wide == Verdict.UNCLEAR;
                if (small && unclear) {
                    kept.add(d);
                    continue;
                }
                Log.d(TAG, "Dropped hand-like face candidate " + d.rect);
            }
        } catch (Throwable t) {
            // Verification is a refinement, never a reason to lose the scan.
            Log.w(TAG, "Face verification failed; keeping all candidates", t);
            return dets;
        } finally {
            if (detector != null) detector.close();
        }
        return kept;
    }

    private static boolean needsCheck(NfRect r) {
        float size = Math.max(r.w(), r.h());
        if (size < MIN_CHECK_SIZE) return false;
        // Partial faces at the frame edge cannot be re-cropped reliably.
        return r.l > 0.005f && r.t > 0.005f && r.r < 0.995f && r.b < 0.995f;
    }

    private static FaceDetector newDetector() {
        FaceDetectorOptions options = new FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                .setMinFaceSize(0.08f)
                .build();
        return FaceDetection.getClient(options);
    }

    private static final class Verdict {
        static final int NO_FACE = 0;
        static final int UNCLEAR = 1;
        static final int FACE_OK = 2;
        static final int FACE_BAD = 3;
    }

    /**
     * Crop around {@code face}, re-run ML Kit with landmarks, and judge the
     * eye/nose/mouth layout. Returns {@link Verdict}.
     */
    private static int check(Bitmap bmp, NfRect face, float pad,
                             FaceDetector detector) throws Exception {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int fl = Math.round(face.l * w), ft = Math.round(face.t * h);
        int fr = Math.round(face.r * w), fb = Math.round(face.b * h);
        int fw = Math.max(1, fr - fl), fh = Math.max(1, fb - ft);
        int padX = Math.round(fw * pad), padY = Math.round(fh * pad);
        int x = Math.max(0, fl - padX), y = Math.max(0, ft - padY);
        int x2 = Math.min(w, fr + padX), y2 = Math.min(h, fb + padY);
        int cw = x2 - x, ch = y2 - y;
        if (cw < 24 || ch < 24) return Verdict.NO_FACE;

        float scale = 224f / fw;
        int longest = Math.max(cw, ch);
        if (longest * scale > 640f) scale = 640f / longest;
        if (Math.max(cw, ch) * scale < 120f) scale = 120f / Math.max(cw, ch);
        int sw = Math.max(24, Math.round(cw * scale));
        int sh = Math.max(24, Math.round(ch * scale));

        Bitmap crop = Bitmap.createBitmap(bmp, x, y, cw, ch);
        Bitmap input = crop;
        Bitmap scaled = null;
        try {
            if (sw != cw || sh != ch) {
                scaled = Bitmap.createScaledBitmap(crop, sw, sh, true);
                input = scaled;
            }
            NfRect expected = new NfRect(
                    (fl - x) * scale / sw, (ft - y) * scale / sh,
                    (fr - x) * scale / sw, (fb - y) * scale / sh);
            List<Face> faces = Tasks.await(
                    detector.process(InputImage.fromBitmap(input, 0)),
                    15, TimeUnit.SECONDS);
            Face best = null;
            float bestScore = 0f;
            for (Face f : faces) {
                Rect b = f.getBoundingBox();
                NfRect got = new NfRect(b.left / (float) sw, b.top / (float) sh,
                        b.right / (float) sw, b.bottom / (float) sh);
                float score = Math.max(expected.iou(got), overlapOfSmaller(expected, got) * 0.85f);
                if (score > bestScore) {
                    bestScore = score;
                    best = f;
                }
            }
            if (best == null || bestScore < 0.28f) return Verdict.NO_FACE;
            // Extreme pitch/roll compresses or rotates the landmark layout;
            // trust the detector rather than risk dropping a real face.
            if (Math.abs(best.getHeadEulerAngleX()) > 35f
                    || Math.abs(best.getHeadEulerAngleZ()) > 55f) {
                return Verdict.FACE_OK;
            }

            Rect b = best.getBoundingBox();
            if (b.width() <= 0 || b.height() <= 0) return Verdict.UNCLEAR;
            float[] leftEye = landmark(best, FaceLandmark.LEFT_EYE, b);
            float[] rightEye = landmark(best, FaceLandmark.RIGHT_EYE, b);
            float[] nose = landmark(best, FaceLandmark.NOSE_BASE, b);
            float[] mouthL = landmark(best, FaceLandmark.MOUTH_LEFT, b);
            float[] mouthR = landmark(best, FaceLandmark.MOUTH_RIGHT, b);
            float[] mouthB = landmark(best, FaceLandmark.MOUTH_BOTTOM, b);
            if (count(leftEye, rightEye, nose, mouthL, mouthR, mouthB) < 2) {
                return Verdict.UNCLEAR;
            }
            return plausibleLayout(leftEye, rightEye, nose, mouthL, mouthR, mouthB)
                    ? Verdict.FACE_OK : Verdict.FACE_BAD;
        } finally {
            if (scaled != null && !scaled.isRecycled()) scaled.recycle();
            // The subset may share pixels with bmp; leave it to the GC.
        }
    }

    private static float[] landmark(Face face, int id, Rect box) {
        FaceLandmark lm = face.getLandmark(id);
        if (lm == null) return null;
        return new float[]{
                (lm.getPosition().x - box.left) / box.width(),
                (lm.getPosition().y - box.top) / box.height()
        };
    }

    private static int count(float[]... points) {
        int n = 0;
        for (float[] p : points) if (p != null) n++;
        return n;
    }

    /** Overlap divided by the smaller box, to match a tight landmark box
     *  against a looser contour box. */
    private static float overlapOfSmaller(NfRect a, NfRect b) {
        float il = Math.max(a.l, b.l), it = Math.max(a.t, b.t);
        float ir = Math.min(a.r, b.r), ib = Math.min(a.b, b.b);
        if (ir <= il || ib <= it) return 0f;
        float inter = (ir - il) * (ib - it);
        float min = Math.min(a.area(), b.area());
        return min > 0 ? inter / min : 0f;
    }

    /**
     * Check that the facial landmarks are in plausible relative positions.
     * Coordinates are normalized to the detected face box. This is package
     * visible so the JVM tests can exercise it without ML Kit.
     */
    static boolean plausibleLayout(float[] leftEye, float[] rightEye, float[] nose,
                                   float[] mouthL, float[] mouthR, float[] mouthB) {
        if (!inBox(leftEye) || !inBox(rightEye) || !inBox(nose)
                || !inBox(mouthL) || !inBox(mouthR) || !inBox(mouthB)) {
            return false;
        }
        boolean hasEye = leftEye != null || rightEye != null;
        boolean hasNose = nose != null;
        boolean hasMouth = mouthL != null || mouthR != null || mouthB != null;
        int groups = (hasEye ? 1 : 0) + (hasNose ? 1 : 0) + (hasMouth ? 1 : 0);
        if (groups < 2) return false;

        float eyeY = -1f, eyeMidX = -1f, eyeDist = -1f;
        if (leftEye != null && rightEye != null) {
            eyeY = (leftEye[1] + rightEye[1]) * 0.5f;
            eyeMidX = (leftEye[0] + rightEye[0]) * 0.5f;
            float dx = leftEye[0] - rightEye[0];
            float dy = leftEye[1] - rightEye[1];
            eyeDist = (float) Math.hypot(dx, dy);
            if (eyeDist < 0.16f || eyeDist > 0.90f) return false;
            // Eyes must be roughly level; allow large head roll.
            if (Math.abs(dy) > Math.abs(dx) * 1.35f + 0.18f) return false;
        } else if (leftEye != null || rightEye != null) {
            float[] e = leftEye != null ? leftEye : rightEye;
            eyeY = e[1];
            eyeMidX = e[0];
        }
        if (hasEye && (eyeY < 0.12f || eyeY > 0.62f)) return false;
        if (hasNose && (nose[1] < 0.34f || nose[1] > 0.86f)) return false;

        float mouthY = -1f, mouthX = -1f;
        int mouthN = 0;
        float mx = 0f, my = 0f;
        if (mouthL != null) { mx += mouthL[0]; my += mouthL[1]; mouthN++; }
        if (mouthR != null) { mx += mouthR[0]; my += mouthR[1]; mouthN++; }
        if (mouthB != null) { mx += mouthB[0]; my += mouthB[1]; mouthN++; }
        if (mouthN > 0) {
            mouthX = mx / mouthN;
            mouthY = my / mouthN;
            if (mouthY < 0.52f || mouthY > 1.10f) return false;
        }

        if (hasEye && hasNose && nose[1] < eyeY + 0.03f) return false;
        if (hasNose && hasMouth && mouthY < nose[1] + 0.03f) return false;
        if (hasEye && hasMouth && mouthY < eyeY + 0.12f) return false;

        if (leftEye != null && rightEye != null && hasMouth) {
            // Mouth stays under the eye midpoint even on a turned face.
            float limit = Math.max(0.34f, eyeDist * 0.62f);
            if (Math.abs(mouthX - eyeMidX) > limit) return false;
        }
        if (mouthL != null && mouthR != null) {
            float mouthW = Math.abs(mouthL[0] - mouthR[0]);
            if (mouthW < 0.10f || mouthW > 0.95f) return false;
            if (eyeDist > 0f && mouthW > eyeDist * 1.75f) return false;
        }
        return true;
    }

    private static boolean inBox(float[] p) {
        if (p == null) return true;
        return p[0] >= -0.12f && p[0] <= 1.12f
                && p[1] >= -0.12f && p[1] <= 1.12f;
    }
}
