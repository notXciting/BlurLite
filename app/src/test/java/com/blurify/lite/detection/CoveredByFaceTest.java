package com.blurify.lite.detection;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.blurify.lite.core.Models;
import com.blurify.lite.core.NfRect;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class CoveredByFaceTest {

    private static Models.Track track(Models.Kind kind, NfRect r) {
        Models.Track t = new Models.Track();
        t.kind = kind;
        t.keyframes.add(new Models.Keyframe(0, r));
        return t;
    }

    @Test
    public void faceInsidePersonCovers() {
        NfRect person = new NfRect(0.30f, 0.20f, 0.55f, 0.90f);
        Models.Track face = track(Models.Kind.FACE, new NfRect(0.38f, 0.22f, 0.48f, 0.36f));
        assertTrue(ScanService.coveredByFace(person, Arrays.asList(face)));
    }

    @Test
    public void distantFaceDoesNotCover() {
        NfRect person = new NfRect(0.70f, 0.20f, 0.95f, 0.90f);
        Models.Track face = track(Models.Kind.FACE, new NfRect(0.05f, 0.22f, 0.15f, 0.36f));
        assertFalse(ScanService.coveredByFace(person, Arrays.asList(face)));
    }

    @Test
    public void nonFaceTracksDoNotCover() {
        NfRect person = new NfRect(0.30f, 0.20f, 0.55f, 0.90f);
        Models.Track plate = track(Models.Kind.PLATE, new NfRect(0.38f, 0.22f, 0.48f, 0.36f));
        List<Models.Track> tracks = Arrays.asList(plate);
        assertFalse(ScanService.coveredByFace(person, tracks));
        assertFalse(ScanService.coveredByFace(person, Collections.<Models.Track>emptyList()));
    }
}
