package com.blurify.lite.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Shared enums + data model for BlurLite. Field names deliberately mirror
 *  the concepts found in the traced app (EffectStyle, MaskShape, VoiceEffect,
 *  DetectionKind, FaceTrack/Keyframe, ManualTrack) without copying its code. */
public final class Models {
    private Models() {}

    public enum Kind { FACE, PLATE, PERSON, MANUAL }

    /** Hide styles. Original: Gaussian blur, Pixelate (mosaic), B/W, solid
     *  color, emoji sticker. */
    public enum EffectStyle { GAUSSIAN, PIXELATE, BLACK_WHITE, SOLID, EMOJI }

    public enum MaskShape { RECT, OVAL }

    /** Original voice options: Deep, High, Robot(ic), Custom(pitch cents +
     *  robotic flag). */
    public enum VoiceEffect { NONE, DEEP, HIGH, ROBOT, CUSTOM }

    public static final class Keyframe {
        public long tMs;
        public NfRect rect;
        public Keyframe() {}
        public Keyframe(long tMs, NfRect rect) { this.tMs = tMs; this.rect = rect; }
    }

    /** A tracked (auto-detected) or manual region. For photos there is a
     *  single keyframe at t=0 scoped to a photo index; for video keyframes
     *  span the timeline and are interpolated between. */
    public static final class Track {
        public int id;
        public Kind kind = Kind.FACE;
        public int scopeIndex = -1; // photo index for batch projects, -1 = video/single
        public final List<Keyframe> keyframes = new ArrayList<>();
        public boolean selected = true;  // blur applied (red box in the original)
        public boolean hidden = false;   // Show/Hide toggle
        public String maskFile;          // person segmentation / painted mask PNG, nullable
        public float confidence = 1f;

        public Track() {}

        public NfRect rectAt(long tMs) {
            if (keyframes.isEmpty()) return null;
            if (keyframes.size() == 1) return new NfRect(keyframes.get(0).rect);
            Keyframe first = keyframes.get(0);
            Keyframe last = keyframes.get(keyframes.size() - 1);
            if (tMs <= first.tMs) return new NfRect(first.rect);
            if (tMs >= last.tMs) return new NfRect(last.rect);
            for (int i = 1; i < keyframes.size(); i++) {
                Keyframe b = keyframes.get(i);
                if (tMs <= b.tMs) {
                    Keyframe a = keyframes.get(i - 1);
                    float span = (float) Math.max(1, b.tMs - a.tMs);
                    float f = (tMs - a.tMs) / span;
                    return NfRect.lerp(a.rect, b.rect, f);
                }
            }
            return new NfRect(last.rect);
        }

        public boolean isActiveAt(long tMs) {
            if (keyframes.isEmpty()) return false;
            if (keyframes.size() == 1) return true;
            // A track exists between its first and last keyframe (inclusive),
            // like the original timeline: outside that span nothing is drawn.
            long first = keyframes.get(0).tMs;
            long last = keyframes.get(keyframes.size() - 1).tMs;
            return tMs >= first && tMs <= last;
        }

        public void sortKeyframes() {
            keyframes.sort((x, y) -> Long.compare(x.tMs, y.tMs));
        }

        /** Replace/insert the keyframe at tMs (manual edits, dragging). */
        public void setKeyframe(long tMs, NfRect rect) {
            for (Keyframe k : keyframes) {
                if (k.tMs == tMs) { k.rect = new NfRect(rect); return; }
            }
            keyframes.add(new Keyframe(tMs, rect));
            sortKeyframes();
        }

        public boolean hasKeyframeAt(long tMs) {
            for (Keyframe k : keyframes) if (k.tMs == tMs) return true;
            return false;
        }

        public void removeKeyframeAt(long tMs) {
            keyframes.removeIf(k -> k.tMs == tMs);
        }
    }

    /** One painted stroke (normalized coordinates). For reveal-eraser strokes
     *  and painted manual masks. */
    public static final class Stroke {
        public float radius = 0.03f; // normalized, relative to image width
        public final List<Float> xy = new ArrayList<>(); // x0,y0,x1,y1,...
        public Stroke() {}
        public Stroke(float radius) { this.radius = radius; }
    }

    public static final class MediaEntry {
        public String fileName;      // inside the project dir
        public boolean isVideo;
        public int width, height, rotationDeg;
        public long durationMs;
        public String displayName;
    }

    /** Project document (project.json in the original). Plain POJO; JSON
     *  coding lives in storage/ProjectStore so this stays JVM-testable. */
    public static final class Project {
        public String id;
        public String name = "Untitled";
        public long createdAtMs, updatedAtMs;
        public final List<MediaEntry> media = new ArrayList<>();
        public final List<Track> tracks = new ArrayList<>();
        public final List<Integer> suppressedTrackIds = new ArrayList<>();

        // Global hide style (editor style panel)
        public EffectStyle effectStyle = EffectStyle.GAUSSIAN;
        public MaskShape maskShape = MaskShape.RECT;
        public float intensity = 0.5f;          // 0..1 slider
        public float faceScale = 1.0f;          // global face-box size slider (0.4..2.0)
        public int solidColor = 0xFF000000;     // ARGB
        public String emoji = "\uD83D\uDE00";   // 😀 default emoji
        public boolean keepSelectedSharp = false;

        // Voice (video only, applied to whole video on export)
        public VoiceEffect voiceEffect = VoiceEffect.NONE;
        public float voicePitchCents = 0f;      // custom mode, -1200..+1200
        public boolean voiceRobotic = false;    // custom mode flag

        // Last scan settings (scan dialog toggles)
        public boolean scanFaces = true;
        public boolean scanPlates = true;
        public boolean scanPersons = false;
        public boolean scanPersonFallback = true; // flag people with no visible/detected face
        public boolean scanFast = true;

        // Per-track overrides (double-tap a box in the original)
        public final Map<Integer, Integer> trackColors = new HashMap<>();
        public final Map<Integer, String> trackEmojis = new HashMap<>();
        public final Map<Integer, Float> trackScales = new HashMap<>();
        public final Map<Integer, List<Stroke>> revealStrokes = new HashMap<>();
        public final Map<Integer, List<Stroke>> paintStrokes = new HashMap<>();

        public int nextTrackId() {
            int max = 0;
            for (Track t : tracks) max = Math.max(max, t.id);
            for (Integer i : suppressedTrackIds) max = Math.max(max, i);
            return max + 1;
        }

        public Track trackById(int id) {
            for (Track t : tracks) if (t.id == id) return t;
            return null;
        }

        public boolean isBatch() { return media.size() > 1; }
        public boolean isVideoProject() {
            return !media.isEmpty() && media.get(0).isVideo;
        }
    }
}
