package com.blurify.lite.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Groups per-frame detections into tracks across a sampled video.
 * Pipeline (same shape as the traced app's face_track_grouper +
 * hungarian + kalman_box_tracker):
 *   frame-to-frame Hungarian matching on 1-IoU cost against the
 *   Kalman-predicted box, then Kalman smoothing of the matched boxes.
 * Output tracks carry keyframes at the sampled times; the editor/export
 * interpolate between keyframes for every rendered frame.
 */
public final class TrackGrouper {

    public static final class RawDet {
        public NfRect rect;
        public float confidence = 1f;
        public Models.Kind kind = Models.Kind.FACE;
        public RawDet() {}
        public RawDet(NfRect rect, float confidence, Models.Kind kind) {
            this.rect = rect; this.confidence = confidence; this.kind = kind;
        }
    }

    public static final class FrameDets {
        public long tMs;
        public final List<RawDet> dets = new ArrayList<>();
        public FrameDets(long tMs) { this.tMs = tMs; }
    }

    private static final class Active {
        Models.Track track;
        KalmanBox kalman;
        int missedFrames = 0;
        long lastSeenMs;
    }

    /** @param minTrackFrames drop tracks seen fewer times (fast scan = 1,
     *                         precise scan = 2 to fight false positives). */
    public static List<Models.Track> group(List<FrameDets> frames, int firstId,
                                           int minTrackFrames, int scopeIndex) {
        List<Models.Track> finished = new ArrayList<>();
        List<Active> active = new ArrayList<>();
        int nextId = firstId;
        long sampleGapMs = 1000;
        if (frames.size() >= 2) {
            sampleGapMs = Math.max(1, frames.get(1).tMs - frames.get(0).tMs);
        }
        int maxMissed = Math.max(2, (int) Math.round(1500.0 / sampleGapMs));

        for (FrameDets frame : frames) {
            // Retire stale tracks first.
            for (int i = active.size() - 1; i >= 0; i--) {
                Active a = active.get(i);
                if (a.missedFrames > maxMissed) {
                    finished.add(a.track);
                    active.remove(i);
                }
            }
            if (active.isEmpty()) {
                for (RawDet d : frame.dets) {
                    active.add(newActive(d, frame.tMs, nextId++, scopeIndex, finished));
                }
                continue;
            }
            if (frame.dets.isEmpty()) {
                for (Active a : active) a.missedFrames++;
                continue;
            }
            // Cost: 1 - IoU(predicted, detection), gated by kind match.
            double[][] cost = new double[active.size()][frame.dets.size()];
            NfRect[] predicted = new NfRect[active.size()];
            for (int i = 0; i < active.size(); i++) {
                Active a = active.get(i);
                predicted[i] = a.kalman.predictedAt(frame.tMs);
                for (int j = 0; j < frame.dets.size(); j++) {
                    RawDet d = frame.dets.get(j);
                    if (d.kind != a.track.kind) {
                        cost[i][j] = 10.0;
                    } else {
                        float iou = predicted[i].iou(d.rect);
                        // Small center-distance term breaks IoU ties toward
                        // the nearer detection (two crossing faces).
                        float dx = predicted[i].cx() - d.rect.cx();
                        float dy = predicted[i].cy() - d.rect.cy();
                        float dist = (float) Math.sqrt(dx * dx + dy * dy);
                        cost[i][j] = (1.0 - iou) + 0.15 * dist;
                    }
                }
            }
            int[] match = Hungarian.assign(cost);
            boolean[] detUsed = new boolean[frame.dets.size()];
            for (int i = 0; i < active.size(); i++) {
                int j = match[i];
                if (j < 0) continue;
                RawDet d = frame.dets.get(j);
                float iou = predicted[i].iou(d.rect);
                if (iou < 0.20f) continue; // too far: treat as new object
                Active a = active.get(i);
                NfRect smoothed = a.kalman.update(d.rect, frame.tMs);
                a.track.keyframes.add(new Models.Keyframe(frame.tMs, smoothed));
                a.track.confidence = Math.max(a.track.confidence, d.confidence);
                a.lastSeenMs = frame.tMs;
                a.missedFrames = 0;
                detUsed[j] = true;
            }
            for (int i = active.size() - 1; i >= 0; i--) {
                Active a = active.get(i);
                boolean matched = a.lastSeenMs == frame.tMs;
                if (!matched) a.missedFrames++;
            }
            for (int j = 0; j < frame.dets.size(); j++) {
                if (!detUsed[j]) {
                    active.add(newActive(frame.dets.get(j), frame.tMs, nextId++, scopeIndex, finished));
                }
            }
        }
        finished.addAll(tracksOf(active));

        List<Models.Track> out = new ArrayList<>();
        for (Models.Track t : finished) {
            t.sortKeyframes();
            if (t.keyframes.size() >= minTrackFrames) out.add(t);
        }
        return out;
    }

    private static List<Models.Track> tracksOf(List<Active> actives) {
        List<Models.Track> out = new ArrayList<>();
        for (Active a : actives) out.add(a.track);
        return out;
    }

    private static Active newActive(RawDet d, long tMs, int id, int scopeIndex,
                                    List<Models.Track> finishedIgnored) {
        Active a = new Active();
        a.track = new Models.Track();
        a.track.id = id;
        a.track.kind = d.kind;
        a.track.selected = false; // detected ≠ hiding yet: user applies via tap / Select all
        a.track.scopeIndex = scopeIndex;
        a.track.confidence = d.confidence;
        a.track.keyframes.add(new Models.Keyframe(tMs, new NfRect(d.rect)));
        a.kalman = new KalmanBox(d.rect);
        a.lastSeenMs = tMs;
        a.missedFrames = 0;
        return a;
    }

    /** Heuristic face plausibility (original: core/face_heuristic_scorer.dart).
     *  Faces are taller than wide-ish; extreme aspects are usually detector
     *  false alarms. Returns 0..1 multiplier on detector confidence. */
    public static float faceHeuristicScore(NfRect rect, float confidence) {
        float aspect = rect.aspect();
        if (aspect <= 0) return 0f;
        double ideal = 0.85;
        double dev = Math.abs(Math.log(aspect / ideal));
        float aspectScore = (float) Math.exp(-dev * dev * 1.5);
        float sizeScore = 1f;
        float minSide = Math.min(rect.w(), rect.h());
        if (minSide < 0.03f) sizeScore = 0.5f;       // tiny boxes are noise-prone
        else if (minSide < 0.06f) sizeScore = 0.8f;
        return confidence * aspectScore * sizeScore;
    }
}
