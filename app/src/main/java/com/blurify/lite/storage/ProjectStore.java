package com.blurify.lite.storage;

import android.content.Context;

import com.blurify.lite.core.Models;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * On-disk project store. Layout mirrors the traced app's concept:
 *   projects/<id>/project.json + copied media + poster.jpg + mask PNGs.
 * The original gallery file is never modified; the project works on its copy.
 * Schema is versioned ("Unsupported project schema v…" gate in the original).
 */
public final class ProjectStore {
    public static final int SCHEMA = 1;
    private final File root;

    public ProjectStore(Context ctx) {
        root = new File(ctx.getFilesDir(), "projects");
        //noinspection ResultOfMethodCallIgnored
        root.mkdirs();
    }

    public String newId() { return UUID.randomUUID().toString(); }

    public File dir(String id) {
        File d = new File(root, id);
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    public File mediaFile(Models.Project p, Models.MediaEntry e) {
        return new File(dir(p.id), e.fileName);
    }

    public File maskFile(Models.Project p, String name) {
        return new File(dir(p.id), name);
    }

    public File posterFile(Models.Project p) {
        return new File(dir(p.id), "poster.jpg");
    }

    public void save(Models.Project p) throws IOException, JSONException {
        p.updatedAtMs = System.currentTimeMillis();
        File f = new File(dir(p.id), "project.json");
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(toJson(p).toString(1).getBytes(StandardCharsets.UTF_8));
        }
    }

    public Models.Project load(String id) throws IOException, JSONException {
        File f = new File(dir(id), "project.json");
        if (!f.exists()) throw new IOException("project file missing: " + id);
        String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        return fromJson(new JSONObject(text));
    }

    public static final class Summary {
        public String id, name;
        public long updatedAtMs;
        public boolean isVideo;
        public int mediaCount;
        public File poster;
        public File dir;
    }

    public List<Summary> list() {
        List<Summary> out = new ArrayList<>();
        File[] dirs = root.listFiles(File::isDirectory);
        if (dirs == null) return out;
        for (File d : dirs) {
            try {
                Models.Project p = load(d.getName());
                Summary s = new Summary();
                s.id = p.id; s.name = p.name; s.updatedAtMs = p.updatedAtMs;
                s.isVideo = p.isVideoProject();
                s.mediaCount = p.media.size();
                s.poster = new File(d, "poster.jpg");
                if (!s.poster.exists()) s.poster = null;
                s.dir = d;
                out.add(s);
            } catch (Exception ignored) {
                // Corrupt/foreign folder: skip it rather than crash the list.
            }
        }
        out.sort(Comparator.comparingLong((Summary s) -> -s.updatedAtMs));
        return out;
    }

    public void delete(String id) {
        deleteRecursive(new File(root, id));
    }

    public static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ---------- JSON codec ----------

    public static JSONObject toJson(Models.Project p) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("schema", SCHEMA);
        o.put("id", p.id);
        o.put("name", p.name);
        o.put("createdAtMs", p.createdAtMs);
        o.put("updatedAtMs", p.updatedAtMs);
        JSONArray media = new JSONArray();
        for (Models.MediaEntry e : p.media) {
            JSONObject m = new JSONObject();
            m.put("fileName", e.fileName);
            m.put("isVideo", e.isVideo);
            m.put("width", e.width); m.put("height", e.height);
            m.put("rotationDeg", e.rotationDeg);
            m.put("durationMs", e.durationMs);
            m.put("displayName", e.displayName == null ? "" : e.displayName);
            media.put(m);
        }
        o.put("media", media);
        JSONArray tracks = new JSONArray();
        for (Models.Track t : p.tracks) {
            JSONObject tr = new JSONObject();
            tr.put("id", t.id);
            tr.put("kind", t.kind.name());
            tr.put("scopeIndex", t.scopeIndex);
            tr.put("selected", t.selected);
            tr.put("hidden", t.hidden);
            tr.put("confidence", t.confidence);
            if (t.maskFile != null) tr.put("maskFile", t.maskFile);
            JSONArray kfs = new JSONArray();
            for (Models.Keyframe k : t.keyframes) {
                JSONObject kf = new JSONObject();
                kf.put("tMs", k.tMs);
                kf.put("l", k.rect.l); kf.put("t", k.rect.t);
                kf.put("r", k.rect.r); kf.put("b", k.rect.b);
                kfs.put(kf);
            }
            tr.put("keyframes", kfs);
            tracks.put(tr);
        }
        o.put("tracks", tracks);
        JSONArray sup = new JSONArray();
        for (Integer i : p.suppressedTrackIds) sup.put(i);
        o.put("suppressedTrackIds", sup);
        o.put("effectStyle", p.effectStyle.name());
        o.put("maskShape", p.maskShape.name());
        o.put("intensity", p.intensity);
        o.put("faceScale", p.faceScale);
        o.put("solidColor", p.solidColor);
        o.put("emoji", p.emoji);
        o.put("keepSelectedSharp", p.keepSelectedSharp);
        o.put("voiceEffect", p.voiceEffect.name());
        o.put("voicePitchCents", p.voicePitchCents);
        o.put("voiceRobotic", p.voiceRobotic);
        o.put("scanFaces", p.scanFaces);
        o.put("scanPlates", p.scanPlates);
        o.put("scanPersons", p.scanPersons);
        o.put("scanPersonFallback", p.scanPersonFallback);
        o.put("scanFast", p.scanFast);
        o.put("trackColors", intMapJson(p.trackColors));
        o.put("trackScales", floatMapJson(p.trackScales));
        JSONObject em = new JSONObject();
        for (java.util.Map.Entry<Integer, String> e : p.trackEmojis.entrySet()) {
            em.put(String.valueOf(e.getKey()), e.getValue());
        }
        o.put("trackEmojis", em);
        o.put("revealStrokes", strokesMapJson(p.revealStrokes));
        o.put("paintStrokes", strokesMapJson(p.paintStrokes));
        return o;
    }

    public static Models.Project fromJson(JSONObject o) throws JSONException, IOException {
        int schema = o.optInt("schema", 1);
        if (schema > SCHEMA) throw new IOException("Unsupported project schema v" + schema);
        Models.Project p = new Models.Project();
        p.id = o.getString("id");
        p.name = o.optString("name", "Untitled");
        p.createdAtMs = o.optLong("createdAtMs");
        p.updatedAtMs = o.optLong("updatedAtMs");
        JSONArray media = o.optJSONArray("media");
        if (media != null) {
            for (int i = 0; i < media.length(); i++) {
                JSONObject m = media.getJSONObject(i);
                Models.MediaEntry e = new Models.MediaEntry();
                e.fileName = m.getString("fileName");
                e.isVideo = m.optBoolean("isVideo");
                e.width = m.optInt("width"); e.height = m.optInt("height");
                e.rotationDeg = m.optInt("rotationDeg");
                e.durationMs = m.optLong("durationMs");
                e.displayName = m.optString("displayName");
                p.media.add(e);
            }
        }
        JSONArray tracks = o.optJSONArray("tracks");
        if (tracks != null) {
            for (int i = 0; i < tracks.length(); i++) {
                JSONObject tr = tracks.getJSONObject(i);
                Models.Track t = new Models.Track();
                t.id = tr.getInt("id");
                t.kind = enumOr(Models.Kind.class, tr.optString("kind"), Models.Kind.FACE);
                t.scopeIndex = tr.optInt("scopeIndex", -1);
                t.selected = tr.optBoolean("selected", true);
                t.hidden = tr.optBoolean("hidden", false);
                t.confidence = (float) tr.optDouble("confidence", 1.0);
                t.maskFile = tr.has("maskFile") ? tr.optString("maskFile") : null;
                JSONArray kfs = tr.optJSONArray("keyframes");
                if (kfs != null) {
                    for (int j = 0; j < kfs.length(); j++) {
                        JSONObject kf = kfs.getJSONObject(j);
                        com.blurify.lite.core.NfRect r = new com.blurify.lite.core.NfRect(
                                (float) kf.getDouble("l"), (float) kf.getDouble("t"),
                                (float) kf.getDouble("r"), (float) kf.getDouble("b"));
                        t.keyframes.add(new Models.Keyframe(kf.getLong("tMs"), r));
                    }
                }
                t.sortKeyframes();
                p.tracks.add(t);
            }
        }
        JSONArray sup = o.optJSONArray("suppressedTrackIds");
        if (sup != null) for (int i = 0; i < sup.length(); i++) p.suppressedTrackIds.add(sup.getInt(i));
        p.effectStyle = enumOr(Models.EffectStyle.class, o.optString("effectStyle"), Models.EffectStyle.GAUSSIAN);
        p.maskShape = enumOr(Models.MaskShape.class, o.optString("maskShape"), Models.MaskShape.RECT);
        p.intensity = (float) o.optDouble("intensity", 0.5);
        p.faceScale = (float) o.optDouble("faceScale", 1.0);
        p.solidColor = o.optInt("solidColor", 0xFF000000);
        p.emoji = o.optString("emoji", p.emoji);
        p.keepSelectedSharp = o.optBoolean("keepSelectedSharp", false);
        p.voiceEffect = enumOr(Models.VoiceEffect.class, o.optString("voiceEffect"), Models.VoiceEffect.NONE);
        p.voicePitchCents = (float) o.optDouble("voicePitchCents", 0);
        p.voiceRobotic = o.optBoolean("voiceRobotic", false);
        p.scanFaces = o.optBoolean("scanFaces", true);
        p.scanPlates = o.optBoolean("scanPlates", true);
        p.scanPersons = o.optBoolean("scanPersons", false);
        p.scanPersonFallback = o.optBoolean("scanPersonFallback", true);
        p.scanFast = o.optBoolean("scanFast", true);
        readIntMap(o.optJSONObject("trackColors"), p.trackColors);
        readFloatMap(o.optJSONObject("trackScales"), p.trackScales);
        JSONObject em = o.optJSONObject("trackEmojis");
        if (em != null) {
            java.util.Iterator<String> keys = em.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                p.trackEmojis.put(Integer.valueOf(k), em.getString(k));
            }
        }
        readStrokesMap(o.optJSONObject("revealStrokes"), p.revealStrokes);
        readStrokesMap(o.optJSONObject("paintStrokes"), p.paintStrokes);
        return p;
    }

    private static <E extends Enum<E>> E enumOr(Class<E> cls, String name, E fallback) {
        try { return Enum.valueOf(cls, name); } catch (Exception e) { return fallback; }
    }

    private static JSONObject intMapJson(java.util.Map<Integer, Integer> map) throws JSONException {
        JSONObject o = new JSONObject();
        for (java.util.Map.Entry<Integer, Integer> e : map.entrySet()) {
            o.put(String.valueOf(e.getKey()), e.getValue());
        }
        return o;
    }

    private static JSONObject floatMapJson(java.util.Map<Integer, Float> map) throws JSONException {
        JSONObject o = new JSONObject();
        for (java.util.Map.Entry<Integer, Float> e : map.entrySet()) {
            o.put(String.valueOf(e.getKey()), e.getValue());
        }
        return o;
    }

    private static void readIntMap(JSONObject o, java.util.Map<Integer, Integer> out) throws JSONException {
        if (o == null) return;
        java.util.Iterator<String> keys = o.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            out.put(Integer.valueOf(k), o.getInt(k));
        }
    }

    private static void readFloatMap(JSONObject o, java.util.Map<Integer, Float> out) throws JSONException {
        if (o == null) return;
        java.util.Iterator<String> keys = o.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            out.put(Integer.valueOf(k), (float) o.getDouble(k));
        }
    }

    private static JSONObject strokesMapJson(java.util.Map<Integer, List<Models.Stroke>> map)
            throws JSONException {
        JSONObject o = new JSONObject();
        for (java.util.Map.Entry<Integer, List<Models.Stroke>> e : map.entrySet()) {
            JSONArray arr = new JSONArray();
            for (Models.Stroke s : e.getValue()) {
                JSONObject so = new JSONObject();
                so.put("radius", s.radius);
                JSONArray xy = new JSONArray();
                for (Float f : s.xy) xy.put(f);
                so.put("xy", xy);
                arr.put(so);
            }
            o.put(String.valueOf(e.getKey()), arr);
        }
        return o;
    }

    private static void readStrokesMap(JSONObject o, java.util.Map<Integer, List<Models.Stroke>> out)
            throws JSONException {
        if (o == null) return;
        java.util.Iterator<String> keys = o.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            JSONArray arr = o.getJSONArray(k);
            List<Models.Stroke> list = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject so = arr.getJSONObject(i);
                Models.Stroke s = new Models.Stroke((float) so.optDouble("radius", 0.03));
                JSONArray xy = so.optJSONArray("xy");
                if (xy != null) for (int j = 0; j < xy.length(); j++) s.xy.add((float) xy.getDouble(j));
                list.add(s);
            }
            out.put(Integer.valueOf(k), list);
        }
    }

    /** Free disk space in bytes (scan/export preflight in the original). */
    public static long freeBytes(File dir) {
        try {
            android.os.StatFs fs = new android.os.StatFs(dir.getAbsolutePath());
            return fs.getAvailableBytes();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    public static List<File> sortedCopies(File[] files) {
        List<File> list = new ArrayList<>();
        if (files != null) Collections.addAll(list, files);
        list.sort(Comparator.comparingLong(File::lastModified));
        return list;
    }
}
