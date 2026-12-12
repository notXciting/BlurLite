package com.blurify.lite.media;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;

import com.blurify.lite.core.Models;
import com.blurify.lite.storage.ProjectStore;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/** Creates a project from picked/shared media: copies the file into app
 *  storage (originals untouched), probes it, writes project.json + poster,
 *  and remembers a fingerprint for the "You already have a project for
 *  this" check. Mirrors features/import/* behaviour. */
public final class ImportHelper {
    private ImportHelper() {}

    public static final long MAX_VIDEO_MS = 10 * 60 * 1000L;

    public static String extensionFor(String mime, String displayName) {
        if (displayName != null) {
            int dot = displayName.lastIndexOf('.');
            if (dot > 0 && dot < displayName.length() - 1 && displayName.length() - dot <= 5) {
                return displayName.substring(dot + 1).toLowerCase(java.util.Locale.US);
            }
        }
        if (mime == null) return "jpg";
        switch (mime) {
            case "image/png": return "png";
            case "image/webp": return "webp";
            case "image/heic": return "heic";
            case "video/mp4": return "mp4";
            case "video/quicktime": return "mov";
            case "video/webm": return "webm";
            case "video/3gpp": return "3gp";
            default: return mime.startsWith("video/") ? "mp4" : "jpg";
        }
    }

    public static boolean isVideo(Context ctx, Uri uri) throws Exception {
        String type = ctx.getContentResolver().getType(uri);
        if (type != null) return type.startsWith("video/");
        String name = MediaUtil.displayName(ctx, uri).toLowerCase(java.util.Locale.US);
        return name.endsWith(".mp4") || name.endsWith(".mov") || name.endsWith(".webm")
                || name.endsWith(".mkv") || name.endsWith(".3gp") || name.endsWith(".avi");
    }

    /** Find an existing project whose first media file has this fingerprint. */
    public static String findDuplicate(ProjectStore store, String fingerprint) {
        if (fingerprint == null) return null;
        for (ProjectStore.Summary s : store.list()) {
            try {
                File fp = new File(s.dir, "fingerprint.txt");
                if (!fp.exists()) continue;
                String saved = new String(Files.readAllBytes(fp.toPath()), StandardCharsets.UTF_8).trim();
                if (saved.equals(fingerprint)) return s.id;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    public static final class Result {
        public Models.Project project;
        public String fingerprint;
        public boolean videoTooLong;
    }

    public static Result importUris(Context ctx, ProjectStore store, List<Uri> uris) throws Exception {
        if (uris == null || uris.isEmpty()) throw new IOExceptionCompat("no media");
        boolean firstIsVideo = isVideo(ctx, uris.get(0));
        // Batch mode is photos-together; a video import is a single project.
        List<Uri> chosen = firstIsVideo ? uris.subList(0, 1) : uris;

        String id = store.newId();
        File dir = store.dir(id);
        Models.Project p = new Models.Project();
        p.id = id;
        p.createdAtMs = System.currentTimeMillis();
        // Start from the user's last style settings (effect, shape,
        // intensity, face size, color, emoji, keep-sharp) instead of
        // factory defaults, so they don't re-adjust for every new photo.
        new com.blurify.lite.storage.Prefs(ctx).applyStyleDefaults(p);
        Result result = new Result();

        for (int i = 0; i < chosen.size(); i++) {
            Uri uri = chosen.get(i);
            String mime = ctx.getContentResolver().getType(uri);
            String display = MediaUtil.displayName(ctx, uri);
            String ext = extensionFor(mime, display);
            String fileName = "media" + i + "." + ext;
            File dest = new File(dir, fileName);
            MediaUtil.copyUri(ctx, uri, dest);

            Models.MediaEntry e = new Models.MediaEntry();
            e.fileName = fileName;
            e.displayName = display;
            if (isVideo(ctx, uri)) {
                MediaUtil.VideoInfo v = MediaUtil.probeVideo(dest);
                e.isVideo = true;
                e.width = v.width; e.height = v.height;
                e.rotationDeg = v.rotationDeg;
                e.durationMs = v.durationMs;
                if (v.durationMs > MAX_VIDEO_MS) result.videoTooLong = true;
            } else {
                MediaUtil.ImageInfo im = MediaUtil.probeImage(dest);
                e.isVideo = false;
                e.width = im.width; e.height = im.height;
                e.rotationDeg = 0;
                if (im.width <= 0) throw new IOExceptionCompat("could not read image: " + display);
            }
            p.media.add(e);
            if (i == 0) {
                result.fingerprint = MediaUtil.fingerprint(dest);
                p.name = cleanProjectName(display, e.isVideo);
            }
        }
        if (p.media.isEmpty()) throw new IOExceptionCompat("no media imported");

        store.save(p);

        File fpFile = new File(dir, "fingerprint.txt");
        try (FileOutputStream fos = new FileOutputStream(fpFile)) {
            fos.write((result.fingerprint == null ? "" : result.fingerprint)
                    .getBytes(StandardCharsets.UTF_8));
        }

        writePoster(store, p, dir);
        result.project = p;
        return result;
    }

    private static void writePoster(ProjectStore store, Models.Project p, File dir) {
        try {
            Models.MediaEntry first = p.media.get(0);
            File src = new File(dir, first.fileName);
            Bitmap bmp = first.isVideo
                    ? MediaUtil.grabFrame(src, Math.min(500, first.durationMs / 10), 480)
                    : MediaUtil.decodePhoto(src, 480);
            if (bmp == null) return;
            try (FileOutputStream fos = new FileOutputStream(new File(dir, "poster.jpg"))) {
                bmp.compress(Bitmap.CompressFormat.JPEG, 80, fos);
            }
            bmp.recycle();
        } catch (Exception ignored) {
        }
    }

    static String cleanProjectName(String display, boolean isVideo) {
        String n = display;
        int dot = n.lastIndexOf('.');
        if (dot > 0) n = n.substring(0, dot);
        n = n.trim();
        if (n.isEmpty()) n = isVideo ? "Video" : "Photo";
        if (n.length() > 48) n = n.substring(0, 48);
        return n;
    }

    public static class IOExceptionCompat extends Exception {
        public IOExceptionCompat(String msg) { super(msg); }
    }
}
