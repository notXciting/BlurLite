package com.blurify.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.blurify.lite.core.Hungarian;
import com.blurify.lite.core.KalmanBox;
import com.blurify.lite.core.Models;
import com.blurify.lite.core.NfRect;
import com.blurify.lite.core.TrackGrouper;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class CoreTest {

    private static void assertRect(NfRect r, float l, float t, float rr, float b, float eps) {
        assertEquals(l, r.l, eps);
        assertEquals(t, r.t, eps);
        assertEquals(rr, r.r, eps);
        assertEquals(b, r.b, eps);
    }

    @Test
    public void iouKnownValues() {
        NfRect a = new NfRect(0, 0, 0.5f, 0.5f);
        NfRect same = new NfRect(0, 0, 0.5f, 0.5f);
        NfRect disjoint = new NfRect(0.6f, 0.6f, 1, 1);
        NfRect half = new NfRect(0.25f, 0, 0.75f, 0.5f);
        assertEquals(1.0f, a.iou(same), 1e-6f);
        assertEquals(0.0f, a.iou(disjoint), 1e-6f);
        // inter=0.25*0.5=0.125, union=0.25+0.25-0.125=0.375 -> 1/3
        assertEquals(1f / 3f, a.iou(half), 1e-5);
    }

    @Test
    public void hungarianFindsOptimum() {
        double[][] cost = {
                {4, 1, 3},
                {2, 0, 5},
                {3, 2, 2},
        };
        // optimal: (0,1)=1,(1,0)=2,(2,2)=2 total 5
        int[] m = Hungarian.assign(cost);
        assertEquals(1, m[0]);
        assertEquals(0, m[1]);
        assertEquals(2, m[2]);
    }

    @Test
    public void hungarianRectangular() {
        double[][] cost = {
                {1, 9},
                {9, 1},
                {5, 5},
        };
        int[] m = Hungarian.assign(cost);
        assertEquals(1, m[0] == 0 || m[0] == 1 ? 1 : -1, 0); // row0 matched somewhere
        assertTrue(m[0] == 0 && m[1] == 1 || m[0] == 1 && m[1] == 0);
        // one row must be unmatched (3 rows, 2 cols)
        int unmatched = 0;
        for (int v : m) if (v < 0) unmatched++;
        assertEquals(1, unmatched);
    }

    @Test
    public void kalmanSmoothsJitter() {
        KalmanBox kb = new KalmanBox(new NfRect(0.40f, 0.40f, 0.60f, 0.60f));
        NfRect out = null;
        for (int i = 1; i <= 20; i++) {
            // alternating jitter around the true box
            float dx = (i % 2 == 0) ? 0.02f : -0.02f;
            out = kb.update(new NfRect(0.40f + dx, 0.40f, 0.60f + dx, 0.60f), i * 33L);
        }
        // smoothed center should be closer to truth than raw jitter amplitude
        assertEquals(0.50f, out.cx(), 0.01f);
        assertEquals(0.50f, out.cy(), 0.01f);
    }

    @Test
    public void kalmanFollowsMotion() {
        KalmanBox kb = new KalmanBox(new NfRect(0.10f, 0.10f, 0.30f, 0.30f));
        NfRect out = null;
        for (int i = 0; i <= 30; i++) {
            float l = 0.10f + i * 0.01f;
            out = kb.update(new NfRect(l, 0.10f, l + 0.20f, 0.30f), i * 100L);
        }
        assertEquals(0.40f, out.l, 0.03f);
    }

    @Test
    public void trackInterpolation() {
        Models.Track track = new Models.Track();
        track.keyframes.add(new Models.Keyframe(0, new NfRect(0, 0, 0.2f, 0.2f)));
        track.keyframes.add(new Models.Keyframe(1000, new NfRect(0.4f, 0, 0.6f, 0.2f)));
        assertRect(track.rectAt(0), 0, 0, 0.2f, 0.2f, 1e-6f);
        assertRect(track.rectAt(500), 0.2f, 0, 0.4f, 0.2f, 1e-6f);
        assertRect(track.rectAt(5000), 0.4f, 0, 0.6f, 0.2f, 1e-6f);
        assertRect(track.rectAt(-100), 0, 0, 0.2f, 0.2f, 1e-6f);
        assertTrue(track.isActiveAt(500));
        assertTrue(!track.isActiveAt(5000));
    }

    @Test
    public void videoSingleSampleTrackIsOnlyActiveNearItsSample() {
        // Fast video scans may produce a one-sample track; it must not blur
        // that spot for the whole clip.
        Models.Track track = new Models.Track(); // scope -1 = video, FACE
        track.keyframes.add(new Models.Keyframe(3000, new NfRect(0.1f, 0.1f, 0.2f, 0.2f)));
        assertTrue(track.isActiveAt(2400)); // within the sampling slack
        assertTrue(track.isActiveAt(3000));
        assertTrue(track.isActiveAt(3600));
        assertTrue(!track.isActiveAt(0));
        assertTrue(!track.isActiveAt(6000));
    }

    @Test
    public void manualVideoTrackStaysActiveEverywhere() {
        Models.Track track = new Models.Track();
        track.kind = Models.Kind.MANUAL;
        track.keyframes.add(new Models.Keyframe(3000, new NfRect(0.1f, 0.1f, 0.2f, 0.2f)));
        assertTrue(track.isActiveAt(0));
        assertTrue(track.isActiveAt(3000));
        assertTrue(track.isActiveAt(60_000));
    }

    @Test
    public void videoTrackKeepsShortTailAfterLastSample() {
        Models.Track track = new Models.Track();
        track.keyframes.add(new Models.Keyframe(0, new NfRect(0.1f, 0.1f, 0.2f, 0.2f)));
        track.keyframes.add(new Models.Keyframe(2000, new NfRect(0.2f, 0.1f, 0.3f, 0.2f)));
        assertTrue(track.isActiveAt(2600));
        assertTrue(!track.isActiveAt(3000));
    }

    private static TrackGrouper.FrameDets frame(long t, NfRect... rects) {
        TrackGrouper.FrameDets f = new TrackGrouper.FrameDets(t);
        for (NfRect r : rects) f.dets.add(new TrackGrouper.RawDet(r, 0.9f, Models.Kind.FACE));
        return f;
    }

    @Test
    public void grouperMergesMovingFaceIntoOneTrack() {
        List<TrackGrouper.FrameDets> frames = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            float l = 0.10f + i * 0.02f;
            frames.add(frame(i * 500L, new NfRect(l, 0.1f, l + 0.2f, 0.3f)));
        }
        List<Models.Track> tracks = TrackGrouper.group(frames, 1, 1, -1);
        assertEquals(1, tracks.size());
        assertEquals(10, tracks.get(0).keyframes.size());
        // Detected tracks start unselected (green): user taps or Selects all.
        assertTrue(!tracks.get(0).selected);
        assertEquals(0.28f, tracks.get(0).keyframes.get(9).rect.l, 0.03f);
    }

    @Test
    public void grouperKeepsTwoFacesSeparate() {
        List<TrackGrouper.FrameDets> frames = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            frames.add(frame(i * 500L,
                    new NfRect(0.05f, 0.1f, 0.25f, 0.3f),
                    new NfRect(0.65f, 0.1f, 0.85f, 0.3f)));
        }
        List<Models.Track> tracks = TrackGrouper.group(frames, 1, 2, -1);
        assertEquals(2, tracks.size());
    }

    @Test
    public void grouperDropsShortTracksInPreciseMode() {
        List<TrackGrouper.FrameDets> frames = new ArrayList<>();
        frames.add(frame(0, new NfRect(0.1f, 0.1f, 0.3f, 0.3f)));
        frames.add(frame(500, new NfRect(0.1f, 0.1f, 0.3f, 0.3f),
                new NfRect(0.7f, 0.7f, 0.85f, 0.85f))); // one-frame wonder
        frames.add(frame(1000, new NfRect(0.1f, 0.1f, 0.3f, 0.3f)));
        List<Models.Track> tracks = TrackGrouper.group(frames, 1, 2, -1);
        assertEquals(1, tracks.size());
    }

    @Test
    public void globalFaceScaleAppliesToFaceTracksOnly() {
        Models.Project p = new Models.Project();
        Models.Track face = new Models.Track();
        face.id = 1;
        face.kind = Models.Kind.FACE;
        face.selected = true;
        face.keyframes.add(new Models.Keyframe(0, new NfRect(0.4f, 0.4f, 0.6f, 0.6f)));
        Models.Track plate = new Models.Track();
        plate.id = 2;
        plate.kind = Models.Kind.PLATE;
        plate.selected = true;
        plate.keyframes.add(new Models.Keyframe(0, new NfRect(0.4f, 0.4f, 0.6f, 0.6f)));
        p.tracks.add(face);
        p.tracks.add(plate);
        p.faceScale = 0.8f;
        java.util.List<com.blurify.lite.render.Effects.Region> regions =
                com.blurify.lite.render.Effects.regionsFor(p, 0L, -1, null);
        assertEquals(2, regions.size());
        // Face region shrunk to 80% around its centre; plate untouched.
        assertEquals(0.16f, regions.get(0).rect.w(), 1e-5);
        assertEquals(0.20f, regions.get(1).rect.w(), 1e-5);
    }

    @Test
    public void faceHeuristicPenalizesExtremeAspect() {
        float normal = TrackGrouper.faceHeuristicScore(new NfRect(0.4f, 0.4f, 0.6f, 0.65f), 1f);
        float wide = TrackGrouper.faceHeuristicScore(new NfRect(0.1f, 0.4f, 0.9f, 0.55f), 1f);
        assertTrue(normal > 0.8f);
        assertTrue(wide < normal * 0.6f);
    }
}
