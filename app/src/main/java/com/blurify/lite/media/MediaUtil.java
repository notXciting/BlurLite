package com.blurify.lite.media;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;

/** Import/copy, decode, EXIF rotation, gallery save — the media plumbing
 *  behind features/media_import_service.dart, photo_memory_budget.dart,
 *  frame_grabber.dart and storage/gallery_saver.dart in the traced app. */
public final class MediaUtil {
    private MediaUtil() {}

    public static void copyStream(InputStream in, File out) throws IOException {
        try (OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    public static void copyUri(Context ctx, Uri uri, File out) throws IOException {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("cannot open " + uri);
            copyStream(in, out);
        }
    }

    /** Display name for a content URI (falls back to last path segment). */
    public static String displayName(Context ctx, Uri uri) {
        String name = null;
        try (android.database.Cursor c = ctx.getContentResolver().query(
                uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) {
        }
        if (name == null) {
            String p = uri.getLastPathSegment();
            name = p != null ? p : "media";
        }
        return name;
    }

    public static long sizeOf(Context ctx, Uri uri) {
        try (AssetFileDescriptor afd = ctx.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (afd != null && afd.getLength() > 0) return afd.getLength();
        } catch (Exception ignored) {
        }
        return -1;
    }

    /** Short content fingerprint used to detect "You already have a project
     *  for this" (projectExistsBody in the original). */
    public static String fingerprint(File f) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            return Long.toString(f.length());
        }
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[16 * 1024];
            long head = Math.min(f.length(), 1L << 20);
            long read = 0;
            int n;
            while (read < head && (n = in.read(buf, 0, (int) Math.min(buf.length, head - read))) > 0) {
                md.update(buf, 0, n);
                read += n;
            }
            // Include the tail so same-prefix files still differ.
            if (f.length() > head) {
                try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                    raf.seek(Math.max(0, f.length() - (1L << 18)));
                    byte[] tail = new byte[1 << 18];
                    int tn = raf.read(tail);
                    if (tn > 0) md.update(tail, 0, tn);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(f.length()).append(':');
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public static final class ImageInfo {
        public int width, height, rotationDeg;
        public long megapixels;
    }

    /** Read size + EXIF rotation without decoding pixels. */
    public static ImageInfo probeImage(File f) throws IOException {
        ImageInfo info = new ImageInfo();
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        info.width = opts.outWidth;
        info.height = opts.outHeight;
        info.rotationDeg = exifRotation(f);
        if (info.rotationDeg == 90 || info.rotationDeg == 270) {
            int tmp = info.width; info.width = info.height; info.height = tmp;
        }
        info.megapixels = (long) info.width * info.height / 1_000_000L;
        return info;
    }

    public static int exifRotation(File f) {
        try {
            ExifInterface exif = new ExifInterface(f.getAbsolutePath());
            int o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            switch (o) {
                case ExifInterface.ORIENTATION_ROTATE_90: return 90;
                case ExifInterface.ORIENTATION_ROTATE_180: return 180;
                case ExifInterface.ORIENTATION_ROTATE_270: return 270;
                default: return 0;
            }
        } catch (Exception e) {
            return 0;
        }
    }

    /** Decode a photo capped to maxDim on the long edge (preview/detection).
     *  Applies EXIF rotation so pixels are upright. */
    public static Bitmap decodePhoto(File f, int maxDim) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
        int w = bounds.outWidth, h = bounds.outHeight;
        int sample = 1;
        while (Math.max(w, h) / (sample * 2) >= maxDim && sample < 64) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inMutable = true; // decoded bitmaps are immutable by default; export draws on them
        Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        if (bmp == null) return null;
        return rotate(bmp, exifRotation(f));
    }

    /** Full-resolution decode (export). Caller must check pixel budget first.
     *  Returns a mutable bitmap so the effects renderer can draw on it. */
    public static Bitmap decodePhotoFull(File f) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inMutable = true;
        Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        if (bmp == null) return null;
        return rotate(bmp, exifRotation(f));
    }

    /** Rotate; the result is always mutable (createBitmap with a matrix
     *  returns an immutable bitmap, which Canvas cannot draw on). */
    public static Bitmap rotate(Bitmap bmp, int deg) {
        if (deg == 0 || bmp == null) return bmp;
        Matrix m = new Matrix();
        m.postRotate(deg);
        Bitmap out = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
        if (out != bmp) bmp.recycle();
        if (!out.isMutable()) {
            Bitmap.Config cfg = out.getConfig() != null ? out.getConfig() : Bitmap.Config.ARGB_8888;
            Bitmap mutable = out.copy(cfg, true);
            if (mutable != null) {
                out.recycle();
                return mutable;
            }
        }
        return out;
    }

    public static Bitmap scaleToFit(Bitmap bmp, int maxDim) {
        if (bmp == null) return null;
        int w = bmp.getWidth(), h = bmp.getHeight();
        int longest = Math.max(w, h);
        if (longest <= maxDim) return bmp;
        float s = maxDim / (float) longest;
        Bitmap out = Bitmap.createScaledBitmap(bmp, Math.max(1, (int) (w * s)), Math.max(1, (int) (h * s)), true);
        if (out != bmp) bmp.recycle();
        return out;
    }

    // ---------- video probing / frame grabbing ----------

    public static final class VideoInfo {
        public int width, height, rotationDeg;
        public long durationMs;
        public boolean hasAudio;
    }

    public static VideoInfo probeVideo(File f) throws IOException {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            VideoInfo v = new VideoInfo();
            v.width = parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            v.height = parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            v.durationMs = parseLong(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            v.rotationDeg = parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            v.hasAudio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != null
                    && !"no".equals(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
            return v;
        } catch (Exception e) {
            throw new IOException("cannot probe video: " + e.getMessage());
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }

    public static boolean hasAudioTrack(File f) {
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            ex.release();
        }
    }

    /** True when the file has an audio track holding at least one sample.
     *  A muxer can create an empty audio track; presence alone is not enough
     *  to say the exported file actually has sound. */
    public static boolean hasAudioSamples(File f) {
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    ex.selectTrack(i);
                    // getSampleTime() is -1 only when there is no sample. An
                    // AAC encoder can report a negative first time (priming),
                    // which is still a real sample.
                    return ex.getSampleTime() != -1L;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            ex.release();
        }
    }

    /** Frame at a timestamp, upright (rotation baked), capped size.
     *  Uses the nearest keyframe: fast, but not frame-accurate. */
    public static Bitmap grabFrame(File f, long tMs, int maxDim) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            Bitmap bmp = mmr.getFrameAtTime(tMs * 1000L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (bmp == null) {
                bmp = mmr.getFrameAtTime(tMs * 1000L);
            }
            if (bmp == null) return null;
            int rot = parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            bmp = rotate(bmp, rot);
            return scaleToFit(bmp, maxDim);
        } catch (Exception e) {
            return null;
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }

    /** Reusable exact-frame reader for one file. Not thread-safe: keep one
     *  instance per thread. Reusing it avoids re-parsing the container for
     *  every preview frame. */
    public static final class VideoFrameGrabber implements AutoCloseable {
        private final MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        private final int rotationDeg;
        private final int codedW, codedH;
        private boolean closed;

        private VideoFrameGrabber(File f) throws IOException {
            mmr.setDataSource(f.getAbsolutePath());
            rotationDeg = parseInt(mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            codedW = parseInt(mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            codedH = parseInt(mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
        }

        public static VideoFrameGrabber open(File f) {
            if (f == null || !f.exists()) return null;
            try {
                return new VideoFrameGrabber(f);
            } catch (Exception e) {
                return null;
            }
        }

        /** Decode the frame at tMs. Falls back to the nearest keyframe only if
         *  the exact frame cannot be decoded, so the preview never goes blank. */
        public Bitmap frameAt(long tMs, int maxDim) {
            if (closed) return null;
            long tUs = Math.max(0L, tMs) * 1000L;
            Bitmap bmp = null;
            try {
                if (Build.VERSION.SDK_INT >= 27 && codedW > 0 && codedH > 0) {
                    float s = Math.min(1f, maxDim / (float) Math.max(codedW, codedH));
                    int dw = Math.max(1, Math.round(codedW * s));
                    int dh = Math.max(1, Math.round(codedH * s));
                    bmp = mmr.getScaledFrameAtTime(tUs,
                            MediaMetadataRetriever.OPTION_CLOSEST, dw, dh);
                }
            } catch (Exception ignored) {
                bmp = null;
            }
            if (bmp == null) {
                try {
                    bmp = mmr.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST);
                } catch (Exception ignored) {
                    bmp = null;
                }
            }
            if (bmp == null) {
                try {
                    bmp = mmr.getFrameAtTime(tUs,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                } catch (Exception ignored) {
                    bmp = null;
                }
            }
            if (bmp == null) return null;
            bmp = rotate(bmp, rotationDeg);
            return scaleToFit(bmp, maxDim);
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }

    private static int parseInt(String s) {
        try { return s == null ? 0 : Integer.parseInt(s); } catch (Exception e) { return 0; }
    }

    private static long parseLong(String s) {
        try { return s == null ? 0 : Long.parseLong(s); } catch (Exception e) { return 0; }
    }

    // ---------- saving to the gallery ----------
    //
    // Modern Android (API 29+) needs NO storage permission for this: writing
    // via MediaStore with RELATIVE_PATH=Pictures/<folder> is the sanctioned
    // scoped-storage path, and no "all files access" is required. As a belt-
    // and-braces fallback we also try the app-specific external Pictures
    // directory (also permission-free) and register it with the media scanner.
    // On API 26-28 the caller requests WRITE_EXTERNAL_STORAGE and we write
    // to the public Pictures/Movies folder directly.

    /** Save an encoded image file into Pictures/<folder> (e.g. "BlurLite"). */
    public static Uri saveImageToGallery(Context ctx, File src, String folder, String displayName)
            throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                return insertViaMediaStore(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        "image/jpeg", android.os.Environment.DIRECTORY_PICTURES + "/" + folder,
                        src, displayName);
            } catch (Exception e) {
                android.util.Log.w("BlurLite", "MediaStore image save failed, using fallback", e);
            }
        }
        // Legacy path (API < 29 with permission) and universal fallback.
        File dir = null;
        if (Build.VERSION.SDK_INT < 29) {
            dir = new File(android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_PICTURES), folder);
        }
        if (dir == null || !(dir.mkdirs() || dir.exists())) {
            dir = new File(ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES), folder);
        }
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File out = new File(dir, displayName);
        try (InputStream is = new FileInputStream(src)) { copyStream(is, out); }
        scanFile(ctx, out, "image/jpeg");
        return Uri.fromFile(out);
    }

    /** Save an encoded video file into Movies/<folder> (e.g. "BlurLite"). */
    public static Uri saveVideoToGallery(Context ctx, File src, String folder, String displayName)
            throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                return insertViaMediaStore(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        "video/mp4", android.os.Environment.DIRECTORY_MOVIES + "/" + folder,
                        src, displayName);
            } catch (Exception e) {
                android.util.Log.w("BlurLite", "MediaStore video save failed, using fallback", e);
            }
        }
        File dir = null;
        if (Build.VERSION.SDK_INT < 29) {
            dir = new File(android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_MOVIES), folder);
        }
        if (dir == null || !(dir.mkdirs() || dir.exists())) {
            dir = new File(ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES), folder);
        }
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File out = new File(dir, displayName);
        try (InputStream is = new FileInputStream(src)) { copyStream(is, out); }
        scanFile(ctx, out, "video/mp4");
        return Uri.fromFile(out);
    }

    private static Uri insertViaMediaStore(Context ctx, Uri collection, String mime,
                                           String relativePath, File src, String displayName)
            throws IOException {
        ContentValues cv = new ContentValues();
        cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, displayName);
        cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime);
        cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, relativePath);
        cv.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = ctx.getContentResolver().insert(collection, cv);
        if (uri == null) throw new IOException("MediaStore insert returned null for " + displayName);
        boolean ok = false;
        try {
            try (OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                 InputStream is = new FileInputStream(src)) {
                if (os == null) throw new IOException("cannot open MediaStore output for " + displayName);
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                os.flush();
            }
            ContentValues done = new ContentValues();
            done.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, done, null, null);
            ok = true;
            return uri;
        } finally {
            if (!ok) {
                try { ctx.getContentResolver().delete(uri, null, null); }
                catch (Exception ignored) {}
            }
        }
    }

    private static void scanFile(Context ctx, File f, String mime) {
        try {
            android.media.MediaScannerConnection.scanFile(ctx,
                    new String[]{f.getAbsolutePath()}, new String[]{mime}, null);
        } catch (Exception ignored) {
        }
    }

    public static Intent shareIntent(Uri uri, String mime) {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType(mime);
        i.putExtra(Intent.EXTRA_STREAM, uri);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return Intent.createChooser(i, "Share blurred file");
    }

    /** Estimated temp bytes needed to scan a video (original has a disk-space
     *  preflight for scan and export). Rough: sampled frames at 640px JPEG. */
    public static long estimateScanTempBytes(long durationMs, boolean fast) {
        long fps = fast ? 1 : 3;
        long frames = Math.max(1, durationMs / 1000) * fps;
        return frames * 120_000L + 4_000_000L;
    }

    public static long estimateExportBytes(int width, int height, long durationMs) {
        double seconds = Math.max(1, durationMs / 1000.0);
        double mbPerSec = Math.max(0.2, ((double) Math.max(1, width) * height / (1280.0 * 720)) * 0.55);
        return (long) (seconds * mbPerSec * 1_000_000) + 4_000_000L;
    }

}
