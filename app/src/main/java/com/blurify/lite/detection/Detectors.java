package com.blurify.lite.detection;

import android.graphics.Bitmap;
import android.graphics.Rect;

import com.blurify.lite.core.Models;
import com.blurify.lite.core.NfRect;
import com.blurify.lite.core.TrackGrouper;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.Face;
import com.google.mlkit.vision.face.FaceContour;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * On-device detectors.
 * Faces: ML Kit face detection (bundled model — the traced app links the
 * same ML Kit face detector v2 native lib). Fast mode = PERFORMANCE_MODE_FAST,
 * precise = ACCURATE + heuristic scoring (face_heuristic_scorer.dart role).
 *
 * Plates: the original ships a custom plate.tflite detector which we do not
 * copy. We approximate with ML Kit Latin text recognition: line boxes whose
 * text/ shape look like a license plate. Manual boxes remain the fallback,
 * exactly as in the original ("Nothing was found. You can still add areas
 * to blur manually.").
 */
public final class Detectors {
    private Detectors() {}

    public static final class Det {
        public Models.Kind kind;
        public NfRect rect;
        public float confidence = 1f;
        public Bitmap mask; // person segmentation, nullable; caller owns it
    }

    /** Coarse sub-progress (0..100) within the face stage. */
    public interface StageProgress {
        void onProgress(int percent);
    }

    // ---------------- faces ----------------

    public static List<Det> detectFaces(Bitmap bmp, boolean fast) throws Exception {
        return detectFaces(bmp, fast, true, fast ? 0.035f : 0.01f,
                fast ? 0.24f : 0.12f);
    }

    public static List<Det> detectFaces(Bitmap bmp, boolean fast, boolean contours)
            throws Exception {
        return detectFaces(bmp, fast, contours, fast ? 0.035f : 0.01f,
                fast ? 0.24f : 0.12f);
    }

    private static List<Det> detectFaces(Bitmap bmp, boolean fast, boolean contours,
                                         float minFaceSize, float scoreFloor)
            throws Exception {
        int mode = fast ? FaceDetectorOptions.PERFORMANCE_MODE_FAST
                : FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE;
        FaceDetectorOptions options = new FaceDetectorOptions.Builder()
                .setPerformanceMode(mode)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                // Face contour gives the true face oval (incl. chin/jaw); the
                // bounding box alone often ends at the nose/mouth in group
                // photos, leaving the mouth unblurred. See contourRect().
                // Contour mode also limits results to the most prominent face
                // (ML Kit docs), so it is only requested when additional
                // contour-free passes can find everybody else.
                .setContourMode(contours ? FaceDetectorOptions.CONTOUR_MODE_ALL
                        : FaceDetectorOptions.CONTOUR_MODE_NONE)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                // Relative to the (possibly tiled) input width. Precise mode
                // goes low so far/small faces are candidates; the heuristic
                // scorer below filters implausible boxes.
                .setMinFaceSize(minFaceSize)
                .build();
        FaceDetector detector = FaceDetection.getClient(options);
        try {
            InputImage image = InputImage.fromBitmap(bmp, 0);
            List<Face> faces = Tasks.await(detector.process(image), 120, TimeUnit.SECONDS);
            List<Det> out = new ArrayList<>();
            float w = bmp.getWidth(), h = bmp.getHeight();
            for (Face face : faces) {
                NfRect r = contourRect(face, w, h);
                if (r == null) continue;
                r.clamp01();
                if (!r.isValid()) continue;
                // ML Kit gives no confidence; the heuristic scorer stands in.
                float score = TrackGrouper.faceHeuristicScore(r, 1f);
                if (score < scoreFloor) continue;
                Det d = new Det();
                d.kind = Models.Kind.FACE;
                d.rect = r;
                d.confidence = score;
                out.add(d);
            }
            return out;
        } finally {
            detector.close();
        }
    }

    /** Face rect from the ML Kit face contour (true oval outline incl. chin),
     *  falling back to getBoundingBox() when no usable contour exists.
     *  The bounding box alone frequently ends at the nose/mouth in crowded
     *  photos, which left the mouth/chin outside the blur region. */
    static NfRect contourRect(Face face, float w, float h) {
        Rect box = face.getBoundingBox();
        FaceContour contour = face.getContour(FaceContour.FACE);
        if (contour != null && contour.getPoints() != null && contour.getPoints().size() >= 6) {
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (android.graphics.PointF p : contour.getPoints()) {
                if (p.x < minX) minX = p.x;
                if (p.y < minY) minY = p.y;
                if (p.x > maxX) maxX = p.x;
                if (p.y > maxY) maxY = p.y;
            }
            float cw = maxX - minX, ch = maxY - minY;
            // Accept the contour only if it is plausibly face-sized versus
            // the reported bounding box (guards against a degenerate contour
            // on tiny/occluded faces, where the box is more reliable).
            boolean plausible = box == null
                    || (cw >= box.width() * 0.55f && ch >= box.height() * 0.55f);
            if (plausible && cw > 2 && ch > 2) {
                return new NfRect(minX / w, minY / h, maxX / w, maxY / h);
            }
        }
        if (box == null) return null;
        return new NfRect(box.left / w, box.top / h, box.right / w, box.bottom / h);
    }

    /**
     * Face detection with tiling for large images. A far/small face can be
     * 2–3% of a full photo's width — below what single-pass detection on a
     * downscaled bitmap reliably finds. Splitting the image into overlapping
     * tiles makes small faces a larger fraction of each tile input (ML Kit's
     * minFaceSize is relative), then de-duplicating by IoU.
     * Small inputs (video frames) naturally degrade to a single pass.
     *
     * Work happens on a capped copy: fast mode at 2048px, precise at 3072px.
     * That keeps fast scans from paying for pixels ML Kit would only shrink
     * again, while precise keeps its full-resolution passes for tiny faces.
     */
    public static List<Det> detectFacesRobust(Bitmap source, boolean fast) throws Exception {
        return detectFacesRobust(source, fast, !fast, null);
    }

    /**
     * @param verifyLookalikes run the landmark second opinion for large
     *        candidates (photo scans only — video frames would pay the cost
     *        on every sampled frame).
     */
    public static List<Det> detectFacesRobust(Bitmap source, boolean fast,
                                              boolean verifyLookalikes)
            throws Exception {
        return detectFacesRobust(source, fast, verifyLookalikes, null);
    }

    public static List<Det> detectFacesRobust(Bitmap source, boolean fast,
                                              boolean verifyLookalikes,
                                              StageProgress progress)
            throws Exception {
        Bitmap bmp = source;
        boolean own = false;
        int cap = fast ? 2048 : 3072;
        int longest = Math.max(source.getWidth(), source.getHeight());
        if (longest > cap) {
            float s = cap / (float) longest;
            int sw = Math.max(1, Math.round(source.getWidth() * s));
            int sh = Math.max(1, Math.round(source.getHeight() * s));
            try {
                bmp = Bitmap.createScaledBitmap(source, sw, sh, true);
                own = bmp != source;
            } catch (Throwable t) {
                bmp = source;
            }
        }
        try {
            return detectFacesInternal(bmp, fast, verifyLookalikes, progress);
        } finally {
            if (own && bmp != null && !bmp.isRecycled()) bmp.recycle();
        }
    }

    private static List<Det> detectFacesInternal(Bitmap bmp, boolean fast,
                                                 boolean verifyLookalikes,
                                                 StageProgress progress)
            throws Exception {
        int w = bmp.getWidth(), h = bmp.getHeight();

        // Fast mode: fewer, larger tiles at a lower relative face size. The
        // 2048px cap saves 2-4 tile runs versus the old 1500/3072 layout,
        // while 0.03 inside a tile finds faces the old 0.05 full-pass
        // threshold missed. Tiles are contour-free (faster; contours only
        // benefit the single most prominent face per input, and requesting
        // them restricts the result to that one face). Video frames stay
        // single-pass, so their one pass must also be contour-free.
        double tileTarget = fast ? 1200.0 : 1150.0;
        int maxTiles = fast ? 4 : 6;
        int cols = clampInt((int) Math.ceil(w / tileTarget), 1, 3);
        int rows = clampInt((int) Math.ceil(h / tileTarget), 1, 3);
        while (cols * rows > maxTiles) {
            if (cols >= rows) cols--; else rows--;
        }
        boolean tilePass = cols * rows > 1 && (!fast || Math.max(w, h) >= 1600);
        List<int[]> tiles = new ArrayList<>();
        int tileW = w, tileH = h;
        if (tilePass) {
            tileW = Math.min(w, (int) Math.ceil(w / (double) cols * 1.25));
            tileH = Math.min(h, (int) Math.ceil(h / (double) rows * 1.25));
            for (int r = 0; r < rows; r++) {
                for (int c = 0; c < cols; c++) {
                    int x = cols == 1 ? 0 : (int) Math.round(c * (double) (w - tileW) / (cols - 1));
                    int y = rows == 1 ? 0 : (int) Math.round(r * (double) (h - tileH) / (rows - 1));
                    tiles.add(new int[]{x, y});
                }
            }
        }

        // Precise-mode ensemble for large photos (gated to photos: video
        // frames are already capped smaller and would be far too slow):
        // 1) Zoom tiles: smaller (800px) tiles upscaled 1.6x, so tiny far
        //    faces are much larger fractions of the model input.
        // 2) Contour-free full-image pass: catches any marginal face that
        //    contour mode dropped. De-duplication below merges all passes.
        boolean zoomPass = !fast && Math.max(w, h) > 2000;
        List<int[]> ztiles = new ArrayList<>();
        int ztw = w, zth = h;
        if (zoomPass) {
            double zoomTarget = 800.0;
            int zcols = clampInt((int) Math.ceil(w / zoomTarget), 1, 4);
            int zrows = clampInt((int) Math.ceil(h / zoomTarget), 1, 4);
            zoomPass = zcols * zrows > 1;
            if (zoomPass) {
                ztw = Math.min(w, (int) Math.ceil(w / (double) zcols * 1.25));
                zth = Math.min(h, (int) Math.ceil(h / (double) zrows * 1.25));
                for (int r = 0; r < zrows; r++) {
                    for (int c = 0; c < zcols; c++) {
                        int x = zcols == 1 ? 0 : (int) Math.round(c * (double) (w - ztw) / (zcols - 1));
                        int y = zrows == 1 ? 0 : (int) Math.round(r * (double) (h - zth) / (zrows - 1));
                        ztiles.add(new int[]{x, y});
                    }
                }
            }
        }

        int totalWork = 1 + (tilePass ? 1 : 0) + (zoomPass ? 2 : 0);
        int doneWork = 0;
        report(progress, 3);

        // ML Kit returns only the most prominent face when contour mode is
        // requested, so a contour pass must never be the only pass. Tiled
        // scans can still afford contours for that prominent face because
        // the contour-free tiles find everyone else. Single-pass inputs
        // (video frames and small photos) must run contour-free, otherwise
        // Fast mode would report a single face even in a crowded frame.
        boolean contoursFullPass = tilePass;
        List<Det> all = new ArrayList<>(detectFaces(bmp, fast, contoursFullPass,
                fast ? 0.035f : 0.01f, fast ? 0.24f : 0.12f));
        doneWork++;
        report(progress, 3 + 88 * doneWork / totalWork);

        if (tilePass) {
            // Tiles run in parallel on separate detector instances: identical
            // per-tile results (same algorithm), just overlapped in time.
            all.addAll(runTilesParallel(bmp, tiles, tileW, tileH, fast, false, 1f,
                    fast ? 0.03f : 0.008f, fast ? 0.22f : 0.10f));
            doneWork++;
            report(progress, 3 + 88 * doneWork / totalWork);
        }
        if (zoomPass) {
            all.addAll(runTilesParallel(bmp, ztiles, ztw, zth, fast, false, 1.6f,
                    0.008f, 0.10f));
            doneWork++;
            report(progress, 3 + 88 * doneWork / totalWork);
            try {
                all.addAll(detectFaces(bmp, fast, false, 0.01f, 0.10f));
            } catch (Exception ignored) {
                // Catch-all pass is best-effort only.
            }
            doneWork++;
            report(progress, 3 + 88 * doneWork / totalWork);
        }
        // Expand every face box to cover the whole face. ML Kit boxes are
        // tight (often ending at the lips, missing chin/jaw), and tile-edge
        // detections can be clipped to part of a face. Expanding in global
        // coordinates (after tile mapping) fixes both with a modest margin
        // (see expandFaceRect) — enough for the chin, not into the hair.
        for (Det d : all) {
            d.rect = expandFaceRect(d.rect);
        }
        // De-duplicate. Prefer larger boxes (more likely the whole face from
        // the single pass) over clipped partial boxes from a tile edge:
        // sort by confidence × sqrt(area) so a similar-confidence full box
        // wins over a small partial one.
        all.sort((a, b) -> Float.compare(
                b.confidence * (float) Math.sqrt(b.rect.area()),
                a.confidence * (float) Math.sqrt(a.rect.area())));
        List<Det> out = new ArrayList<>();
        for (Det d : all) {
            boolean dup = false;
            for (Det kept : out) {
                if (sameFace(kept.rect, d.rect)) { dup = true; break; }
            }
            if (!dup) out.add(d);
        }
        report(progress, 96);
        // Precise mode gets a second opinion on large candidates so a
        // thumbs-up hand is not blurred as a face. Fast mode keeps its
        // single, cheap pass.
        if (verifyLookalikes) {
            out = FaceVerifier.filter(bmp, out);
        }
        report(progress, 100);
        return out;
    }

    private static void report(StageProgress p, int pct) {
        if (p != null) p.onProgress(clampInt(pct, 0, 100));
    }

    /** Duplicate test that also merges a clipped edge box (mostly contained
     *  in a full box) which raw IoU alone would keep as a second track. */
    static boolean sameFace(NfRect a, NfRect b) {
        if (a.iou(b) > 0.40f) return true;
        float il = Math.max(a.l, b.l), it = Math.max(a.t, b.t);
        float ir = Math.min(a.r, b.r), ib = Math.min(a.b, b.b);
        if (ir <= il || ib <= it) return false;
        float inter = (ir - il) * (ib - it);
        float min = Math.min(a.area(), b.area());
        return min > 0f && inter / min > 0.72f;
    }

    /** Expand a detected face rect by a very slim margin: width ×1.06,
     *  height ×1.10, shifted slightly down. The contour rect already ends at
     *  the chin and hairline, so only a few percent is needed to keep the
     *  mouth/chin inside the blur — deliberately staying off hair and neck.
     *  Users can fine-tune further with the global Face size slider. */
    static NfRect expandFaceRect(NfRect r) {
        float nw = r.w() * 1.06f;
        float nh = r.h() * 1.10f;
        float cx = r.cx();
        float cy = r.cy() + r.h() * 0.01f;
        NfRect out = new NfRect(cx - nw / 2, cy - nh / 2, cx + nw / 2, cy + nh / 2);
        out.clamp01();
        return out.isValid() ? out : r;
    }

    /** Run tile detections concurrently (bounded pool). Each task creates its
     *  own ML Kit detector via detectFaces(), so no sharing issues arise. */
    private static List<Det> runTilesParallel(Bitmap bmp, List<int[]> tiles,
                                              int tileW, int tileH, boolean fast,
                                              boolean contours, float upscale,
                                              float minFaceSize, float scoreFloor) {
        List<Det> out = new ArrayList<>();
        int w = bmp.getWidth(), h = bmp.getHeight();
        int threads = Math.min(3, Math.max(1, tiles.size()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<Det>>> futures = new ArrayList<>();
            for (int[] t : tiles) {
                final int x = t[0], y = t[1];
                futures.add(pool.submit(() -> {
                    List<Det> mapped = new ArrayList<>();
                    Bitmap tile = Bitmap.createBitmap(bmp, x, y, tileW, tileH);
                    Bitmap input = tile;
                    if (upscale > 1f) {
                        int uw = Math.max(1, Math.round(tileW * upscale));
                        int uh = Math.max(1, Math.round(tileH * upscale));
                        input = Bitmap.createScaledBitmap(tile, uw, uh, true);
                    }
                    try {
                        for (Det d : detectFaces(input, fast, contours, minFaceSize, scoreFloor)) {
                            NfRect g = new NfRect(
                                    (x + d.rect.l * tileW) / (float) w,
                                    (y + d.rect.t * tileH) / (float) h,
                                    (x + d.rect.r * tileW) / (float) w,
                                    (y + d.rect.b * tileH) / (float) h);
                            g.clamp01();
                            if (!g.isValid()) continue;
                            Det m = new Det();
                            m.kind = d.kind;
                            m.rect = g;
                            m.confidence = d.confidence;
                            mapped.add(m);
                        }
                    } catch (Exception ignored) {
                        // A failed tile must not abort the whole scan.
                    }
                    if (input != tile && !input.isRecycled()) input.recycle();
                    // Tile is a subset view of bmp; do not recycle it.
                    return mapped;
                }));
            }
            for (Future<List<Det>> f : futures) {
                try { out.addAll(f.get()); } catch (Exception ignored) {}
            }
        } finally {
            pool.shutdownNow();
        }
        return out;
    }

    private static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    // ---------------- plates via text recognition ----------------

    public static List<Det> detectPlates(Bitmap bmp) throws Exception {
        TextRecognizer recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        try {
            InputImage image = InputImage.fromBitmap(bmp, 0);
            Text text = Tasks.await(recognizer.process(image), 120, TimeUnit.SECONDS);
            float w = bmp.getWidth(), h = bmp.getHeight();
            List<Det> candidates = new ArrayList<>();
            for (Text.TextBlock block : text.getTextBlocks()) {
                for (Text.Line line : block.getLines()) {
                    Rect box = line.getBoundingBox();
                    if (box == null) continue;
                    String cleaned = cleanPlateText(line.getText());
                    float score = plateTextScore(cleaned, box, w, h);
                    if (score <= 0) continue;
                    NfRect r = new NfRect(box.left / w, box.top / h, box.right / w, box.bottom / h);
                    r.clamp01();
                    if (!r.isValid()) continue;
                    Det d = new Det();
                    d.kind = Models.Kind.PLATE;
                    d.rect = r.expanded(0.07f);
                    d.confidence = score;
                    candidates.add(d);
                }
            }
            // De-dupe overlapping candidates, keep the best score.
            candidates.sort((a, b) -> Float.compare(b.confidence, a.confidence));
            List<Det> out = new ArrayList<>();
            for (Det d : candidates) {
                boolean dup = false;
                for (Det kept : out) {
                    if (kept.rect.iou(d.rect) > 0.5f) { dup = true; break; }
                }
                if (!dup) out.add(d);
            }
            return out;
        } finally {
            recognizer.close();
        }
    }

    static String cleanPlateText(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toUpperCase(java.util.Locale.US).toCharArray()) {
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) sb.append(c);
        }
        return sb.toString();
    }

    /** 0 = not plate-like. Plates are short alphanumeric strings with a wide,
     *  short box. Requires at least one digit (every common plate format has
     *  digits) — letters-only lines are signs/labels, not plates. */
    static float plateTextScore(String cleaned, Rect box, float imgW, float imgH) {
        int len = cleaned.length();
        if (len < 4 || len > 10) return 0f;
        int digits = 0, letters = 0;
        for (char c : cleaned.toCharArray()) {
            if (Character.isDigit(c)) digits++; else letters++;
        }
        if (digits == 0) return 0f;
        if (letters == 0 && len < 5) return 0f;
        float bw = box.width() / imgW, bh = box.height() / imgH;
        if (bw < 0.04f || bw > 0.70f || bh > 0.35f) return 0f;
        float aspect = bh > 0 ? (box.width() / (float) box.height()) : 0f;
        if (aspect < 1.6f || aspect > 7.5f) return 0f;
        float score = 0.45f;
        if (letters > 0 && digits > 0) score += 0.25f;
        if (len >= 5 && len <= 8) score += 0.15f;
        if (aspect >= 2.2f && aspect <= 5.5f) score += 0.15f;
        return Math.min(1f, score);
    }
}
