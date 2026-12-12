package com.blurify.lite.detection;

import android.content.Context;
import android.graphics.Bitmap;

import com.blurify.lite.core.Models;
import com.blurify.lite.core.NfRect;
import com.blurify.lite.core.TrackGrouper;
import com.blurify.lite.media.MediaUtil;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Scan orchestration (original: detection_orchestrator.dart /
 * detection_controller.dart). Photos: run each enabled detector once.
 * Video: sample frames (fast = 1 fps, precise = 3 fps — exact rates are
 * internal to the original; the visible contract is fast=sooner/fewer,
 * precise=slower/more), group detections into tracks, and hand back
 * keyframed tracks for interpolation at render time.
 */
public final class ScanService {

    public interface Progress {
        void onProgress(int percent, String label);
    }

    public static class Cancelled extends Exception {
        public Cancelled() { super("scan cancelled"); }
    }

    public static final class Result {
        public final List<Models.Track> tracks = new ArrayList<>();
        /** trackId -> full-frame segmentation mask (person, photos only). */
        public final Map<Integer, Bitmap> masks = new HashMap<>();
        public boolean foundSomething() { return !tracks.isEmpty(); }
    }

    private final Context ctx;
    private PersonDetector sharedPersonDetector;

    public ScanService(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    /** Reused across photos/scans: creating the MediaPipe graph per photo in
     *  a batch would dominate the runtime. */
    private PersonDetector personDetector() {
        if (sharedPersonDetector == null) sharedPersonDetector = new PersonDetector(ctx);
        return sharedPersonDetector;
    }

    /** True when a detected face already covers this person (face centre
     *  inside the person box, or substantial overlap) — used by the
     *  person fallback to avoid duplicate face+person tracks. */
    static boolean coveredByFace(NfRect person, List<Models.Track> faces) {
        for (Models.Track t : faces) {
            if (t.kind != Models.Kind.FACE || t.keyframes.isEmpty()) continue;
            NfRect f = t.keyframes.get(0).rect;
            if (person.contains(f.cx(), f.cy())) return true;
            if (person.iou(f) > 0.12f) return true;
        }
        return false;
    }

    private static void checkCancelled(AtomicBoolean cancelled) throws Cancelled {
        if (cancelled != null && cancelled.get()) throw new Cancelled();
    }

    public Result scanPhoto(Bitmap bmp, Models.Project p, int scopeIndex,
                            boolean faces, boolean plates, boolean persons, boolean personFallback,
                            boolean fast,
                            AtomicBoolean cancelled, Progress progress) throws Exception {
        Result result = new Result();
        int nextId = p.nextTrackId();
        // Person fallback: flag people whose faces are not detectable (back
        // of head, profile, looking down) so group photos don't silently
        // miss most people. Only adds uncovered persons; explicit Persons
        // toggle still adds everyone.
        boolean wantFallback = personFallback && faces && !persons;
        int total = (faces ? 1 : 0) + (plates ? 1 : 0) + ((persons || wantFallback) ? 1 : 0);
        int done = 0;
        if (faces) {
            checkCancelled(cancelled);
            progress(progress, pctOf(done, total), "Faces");
            final int faceBase = pctOf(done, total);
            for (Detectors.Det d : Detectors.detectFacesRobust(bmp, fast, !fast,
                    sub -> progress(progress, faceBase + sub / total,
                            !fast && sub >= 96 ? "Double-checking faces" : "Faces"))) {
                result.tracks.add(toTrack(nextId++, d, 0L, scopeIndex));
            }
            done++;
        }
        if (plates) {
            checkCancelled(cancelled);
            progress(progress, pctOf(done, total), "License plates");
            for (Detectors.Det d : Detectors.detectPlates(bmp)) {
                result.tracks.add(toTrack(nextId++, d, 0L, scopeIndex));
            }
            done++;
        }
        if (persons || wantFallback) {
            checkCancelled(cancelled);
            progress(progress, pctOf(done, total), wantFallback ? "People without visible faces" : "People");
            // Run pose detection on a downscaled copy: MediaPipe internally
            // works at ~256px, and feeding it the full 3072px scan bitmap
            // (plus segmentation-mask conversion at that size) spiked memory
            // enough to kill the process on some devices. Normalized rects
            // and later mask scaling are resolution-independent.
            Bitmap smallBmp = null;
            boolean ownSmall = false;
            try {
                int longest = Math.max(bmp.getWidth(), bmp.getHeight());
                if (longest > 1600) {
                    float s = 1600f / longest;
                    smallBmp = Bitmap.createScaledBitmap(bmp,
                            Math.max(1, (int) (bmp.getWidth() * s)),
                            Math.max(1, (int) (bmp.getHeight() * s)), true);
                    ownSmall = true;
                } else {
                    smallBmp = bmp;
                }
                for (Detectors.Det d : personDetector().detectPersons(smallBmp)) {
                    if (wantFallback && coveredByFace(d.rect, result.tracks)) {
                        if (d.mask != null) d.mask.recycle();
                        continue;
                    }
                    Models.Track t = toTrack(nextId++, d, 0L, scopeIndex);
                    if (d.mask != null) result.masks.put(t.id, d.mask);
                    result.tracks.add(t);
                }
            } catch (Throwable t) {
                // A person-stage failure (native init, OOM, ...) must never
                // lose the face/plate results already collected.
                android.util.Log.e("BlurLiteScan", "Person detection failed; keeping face results", t);
            } finally {
                if (ownSmall && smallBmp != null && !smallBmp.isRecycled()) smallBmp.recycle();
            }
            done++;
        }
        progress(progress, 100, "Done");
        return result;
    }

    public Result scanVideo(File video, Models.Project p,
                            boolean faces, boolean plates, boolean fast,
                            AtomicBoolean cancelled, Progress progress) throws Exception {
        MediaUtil.VideoInfo info = MediaUtil.probeVideo(video);
        long duration = Math.max(1, info.durationMs);
        long interval = fast ? 1000L : 334L;
        int maxDim = fast ? 960 : 1440; // larger frames keep far faces detectable
        List<TrackGrouper.FrameDets> allFrames = new ArrayList<>();
        long totalSamples = Math.max(1, duration / interval);
        long sample = 0;
        // Exact frames, not keyframes. OPTION_CLOSEST_SYNC snaps every request
        // to a keyframe, so all samples inside one GOP carried the same image
        // while being labelled with different times - tracks then sat still
        // during playback. One reader is reused for the whole scan so the
        // exact decode stays cheap.
        MediaUtil.VideoFrameGrabber grabber = MediaUtil.VideoFrameGrabber.open(video);
        try {
            for (long t = 0; t < duration; t += interval) {
                checkCancelled(cancelled);
                Bitmap frame = grabber != null ? grabber.frameAt(t, maxDim)
                        : MediaUtil.grabFrame(video, t, maxDim);
                if (frame == null) continue;
                TrackGrouper.FrameDets fd = new TrackGrouper.FrameDets(t);
                try {
                    if (faces) {
                        for (Detectors.Det d : Detectors.detectFacesRobust(frame, fast, false)) {
                            fd.dets.add(new TrackGrouper.RawDet(d.rect, d.confidence, d.kind));
                        }
                    }
                    if (plates) {
                        for (Detectors.Det d : Detectors.detectPlates(frame)) {
                            fd.dets.add(new TrackGrouper.RawDet(d.rect, Math.max(0.6f, d.confidence), d.kind));
                        }
                    }
                } catch (Exception e) {
                    // One bad sampled frame must not abort a 10-minute scan.
                    fd.dets.clear();
                } finally {
                    frame.recycle();
                }
                allFrames.add(fd);
                sample++;
                int pct = (int) (sample * 85 / Math.max(1, totalSamples));
                progress(progress, pct, "Scanning video… " + pct + "%");
            }
        } finally {
            if (grabber != null) grabber.close();
        }

        Result result = new Result();
        int nextId = p.nextTrackId();
        int minFrames = fast ? 1 : 2;
        for (Models.Kind kind : new Models.Kind[]{Models.Kind.FACE, Models.Kind.PLATE}) {
            checkCancelled(cancelled);
            List<TrackGrouper.FrameDets> filtered = new ArrayList<>();
            for (TrackGrouper.FrameDets f : allFrames) {
                TrackGrouper.FrameDets copy = new TrackGrouper.FrameDets(f.tMs);
                for (TrackGrouper.RawDet d : f.dets) {
                    if (d.kind == kind) copy.dets.add(d);
                }
                filtered.add(copy);
            }
            List<Models.Track> tracks = TrackGrouper.group(filtered, nextId, minFrames, -1);
            nextId += tracks.size() + 100; // leave gaps; ids only need uniqueness
            result.tracks.addAll(tracks);
        }
        progress(progress, 100, "Done");
        return result;
    }

    private static Models.Track toTrack(int id, Detectors.Det d, long tMs, int scopeIndex) {
        Models.Track t = new Models.Track();
        t.id = id;
        t.kind = d.kind;
        t.scopeIndex = scopeIndex;
        t.selected = false; // start unselected (green); tap or Select all to blur
        t.confidence = d.confidence;
        t.keyframes.add(new Models.Keyframe(tMs, new NfRect(d.rect)));
        return t;
    }

    private static int pctOf(int done, int total) {
        return total == 0 ? 100 : (int) (done * 100.0 / total);
    }

    private static void progress(Progress p, int pct, String label) {
        if (p != null) p.onProgress(Math.max(0, Math.min(100, pct)), label);
    }
}
