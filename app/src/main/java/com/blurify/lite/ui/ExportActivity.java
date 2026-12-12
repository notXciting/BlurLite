package com.blurify.lite.ui;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.blurify.lite.R;
import com.blurify.lite.core.Models;
import com.blurify.lite.media.MediaUtil;
import com.blurify.lite.media.VideoExporter;
import com.blurify.lite.render.Effects;
import com.blurify.lite.storage.Prefs;
import com.blurify.lite.storage.ProjectStore;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Export screen: preflight (disk space) -> render -> save to gallery.
 *  Photos render at full resolution (capped only for absurdly large images
 *  that would exhaust memory); videos transcode with MediaCodec. A wake
 *  lock keeps the device awake, as in the traced app's keep-open guidance. */
public class ExportActivity extends Activity {
    private static final int REQ_STORAGE = 77;
    private static final long MAX_EXPORT_PIXELS = 16_000_000L;
    private static final int MAX_EXPORT_DIM = 4096;

    private ProjectStore store;
    private Prefs prefs;
    private Models.Project p;
    private TextView tvSummary, tvStatus, tvWarning;
    private ProgressBar progressBar;
    private View successRow;
    private Button btnStart, btnShare, btnCancel, btnOpen;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile boolean running = false;
    private PowerManager.WakeLock wakeLock;
    private final List<Uri> exportedUris = new ArrayList<>();
    private boolean pendingStart = false;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new ProjectStore(this);
        prefs = new Prefs(this);
        try {
            p = store.load(getIntent().getStringExtra("projectId"));
        } catch (Exception e) {
            Toast.makeText(this, "This project can't be opened: its file is missing.", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        setContentView(R.layout.activity_export);
        UiInsets.apply(this);
        tvSummary = findViewById(R.id.tvSummary);
        tvStatus = findViewById(R.id.tvStatus);
        tvWarning = findViewById(R.id.tvWarning);
        progressBar = findViewById(R.id.progressBar);
        successRow = findViewById(R.id.successRow);
        btnStart = findViewById(R.id.btnStart);
        btnShare = findViewById(R.id.btnShare);
        btnCancel = findViewById(R.id.btnCancel);
        btnOpen = findViewById(R.id.btnOpen);

        tvSummary.setText(summaryText());
        loadThumbnail();
        int selectedCount = 0;
        for (Models.Track t : p.tracks) if (t.selected && !t.hidden) selectedCount++;
        if (selectedCount == 0) {
            tvWarning.setText(p.isVideoProject()
                    ? "No areas selected. Your video won't be changed."
                    : "No areas selected. Your photo won't be changed.");
            tvWarning.setVisibility(View.VISIBLE);
        }
        ImageView back = findViewById(R.id.btnExportBack);
        if (back != null) {
            back.setColorFilter(col(R.color.on_surface));
            back.setOnClickListener(v -> finish());
        }
        ImageView info = findViewById(R.id.ivKeepOpenInfo);
        if (info != null) info.setColorFilter(col(R.color.primary));
        btnOpen.setOnClickListener(v -> openInGallery());
        btnStart.setOnClickListener(v -> tryStart());
        btnCancel.setOnClickListener(v -> {
            if (running) {
                cancelled.set(true);
            } else {
                finish();
            }
        });
        btnShare.setOnClickListener(v -> shareExported());
    }

    private String summaryText() {
        StringBuilder sb = new StringBuilder();
        if (p.isVideoProject()) {
            Models.MediaEntry e = p.media.get(0);
            sb.append("Video · ").append(EditorActivity.formatTime(e.durationMs))
                    .append(" · ").append(e.width).append("×").append(e.height).append("\n");
        } else if (p.isBatch()) {
            sb.append(p.media.size()).append(" photos\n");
        } else {
            Models.MediaEntry e = p.media.get(0);
            sb.append("Photo · ").append(e.width).append("×").append(e.height).append("\n");
            if ((long) e.width * e.height > MAX_EXPORT_PIXELS) {
                sb.append("This photo is large and will be exported at a reduced resolution (max ")
                        .append(MAX_EXPORT_DIM).append("px) to protect memory.\n");
            }
        }
        int hidden = 0;
        for (Models.Track t : p.tracks) if (t.selected && !t.hidden) hidden++;
        sb.append(hidden == 1 ? "1 area will be hidden" : hidden + " areas will be hidden").append(" · ");
        sb.append(p.keepSelectedSharp ? "keep selected sharp" : styleName(p.effectStyle));
        sb.append("\nFull-resolution export. No watermark.");
        return sb.toString();
    }

    private static String styleName(Models.EffectStyle s) {
        switch (s) {
            case PIXELATE: return "pixelate";
            case BLACK_WHITE: return "black & white";
            case SOLID: return "solid color";
            case EMOJI: return "emoji";
            default: return "blur";
        }
    }

    private long estimateBytes() {
        if (p.isVideoProject()) {
            Models.MediaEntry e = p.media.get(0);
            return MediaUtil.estimateExportBytes(e.width, e.height, e.durationMs);
        }
        long total = 4_000_000L;
        for (Models.MediaEntry e : p.media) {
            total += Math.max(1_000_000L, (long) e.width * e.height / 2);
        }
        return total;
    }

    private void tryStart() {
        long free = ProjectStore.freeBytes(store.dir(p.id));
        if (free < estimateBytes()) {
            tvStatus.setText("Not enough free space on your device. Free up some storage and try again.");
            return;
        }
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingStart = true;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            return;
        }
        startExport();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_STORAGE) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                if (pendingStart) { pendingStart = false; startExport(); }
            } else {
                pendingStart = false;
                tvStatus.setText("Storage permission is needed to save to the gallery on this Android version.");
            }
        }
    }

    private void startExport() {
        if (running) return;
        running = true;
        cancelled.set(false);
        exportedUris.clear();
        btnStart.setVisibility(View.GONE);
        btnShare.setVisibility(View.GONE);
        btnOpen.setVisibility(View.GONE);
        successRow.setVisibility(View.GONE);
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        btnCancel.setText("Cancel");
        acquireWakeLock();
        new Thread(this::runExport).start();
    }

    private void runExport() {
        try {
            if (p.isVideoProject()) {
                exportVideo();
            } else {
                exportPhotos();
            }
            if (cancelled.get()) {
                ui(() -> {
                    progressBar.setVisibility(View.GONE);
                    tvStatus.setText("Export cancelled.");
                    btnStart.setVisibility(View.VISIBLE);
                });
                return;
            }
            prefs.incSuccessfulExports();
            ui(() -> {
                progressBar.setVisibility(View.GONE);
                successRow.setVisibility(View.VISIBLE);
                tvStatus.setText("Your blurred file is ready.");
                btnShare.setVisibility(View.VISIBLE);
                if (!exportedUris.isEmpty()) btnOpen.setVisibility(View.VISIBLE);
                btnCancel.setText("Done");
                maybePromptReview();
            });
        } catch (VideoExporter.Cancelled e) {
            ui(() -> {
                progressBar.setVisibility(View.GONE);
                tvStatus.setText("Export cancelled.");
                btnStart.setVisibility(View.VISIBLE);
            });
        } catch (Throwable e) {
            android.util.Log.e("BlurLiteExport", "Export failed", e);
            String detail = e.getMessage() != null && !e.getMessage().isEmpty()
                    ? e.getMessage() : e.getClass().getSimpleName();
            ui(() -> {
                progressBar.setVisibility(View.GONE);
                tvStatus.setText("Export failed: " + detail + "\nPlease try again.");
                btnStart.setVisibility(View.VISIBLE);
            });
        } finally {
            running = false;
            releaseWakeLock();
        }
    }

    private void exportPhotos() throws Exception {
        int total = p.media.size();
        List<File> temps = new ArrayList<>();
        try {
            for (int i = 0; i < total; i++) {
                if (cancelled.get()) throw new VideoExporter.Cancelled();
                Models.MediaEntry e = p.media.get(i);
                File src = store.mediaFile(p, e);
                Bitmap bmp;
                long pixels = (long) e.width * e.height;
                if (pixels > MAX_EXPORT_PIXELS) {
                    bmp = MediaUtil.decodePhoto(src, MAX_EXPORT_DIM);
                } else {
                    bmp = MediaUtil.decodePhotoFull(src);
                }
                if (bmp == null) {
                    throw new java.io.IOException("could not decode photo (unsupported format or too large)");
                }
                bmp = Effects.ensureMutable(bmp); // decoded bitmaps are immutable
                Map<Integer, Bitmap> masks = loadMasksFor(i, bmp.getWidth(), bmp.getHeight());
                List<Effects.Region> regions = Effects.regionsFor(p, 0L, i, masks);
                Effects.apply(bmp, p, regions);
                for (Bitmap m : masks.values()) if (m != null && !m.isRecycled()) m.recycle();
                File tmp = new File(store.dir(p.id), "export_" + i + ".jpg");
                boolean encoded;
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    encoded = bmp.compress(Bitmap.CompressFormat.JPEG, 92, fos);
                    fos.flush();
                }
                if (!encoded || tmp.length() == 0) {
                    throw new java.io.IOException("could not encode JPEG");
                }
                bmp.recycle();
                temps.add(tmp);
                final int ii = i;
                ui(() -> {
                    int pct = (int) ((ii + 1) * 70.0 / total);
                    progressBar.setProgress(pct);
                    tvStatus.setText("Exporting… " + pct + "%");
                });
            }
            // Save all to gallery.
            for (int i = 0; i < temps.size(); i++) {
                if (cancelled.get()) throw new VideoExporter.Cancelled();
                String name = "blur_" + sanitize(p.name) + "_" + System.currentTimeMillis() + "_" + i + ".jpg";
                Uri uri = MediaUtil.saveImageToGallery(this, temps.get(i), "BlurLite", name);
                exportedUris.add(uri);
                final int ii = i;
                ui(() -> {
                    int pct = 70 + (int) ((ii + 1) * 30.0 / temps.size());
                    progressBar.setProgress(pct);
                    tvStatus.setText("Saving to gallery… " + pct + "%");
                });
            }
        } finally {
            for (File t : temps) {
                //noinspection ResultOfMethodCallIgnored
                t.delete();
            }
        }
    }

    private void exportVideo() throws Exception {
        File src = store.mediaFile(p, p.media.get(0));
        File tmpOut = new File(store.dir(p.id), "export_temp.mp4");
        Map<Integer, Bitmap> masks = loadAllMasks();
        try {
            VideoExporter.export(src, p, tmpOut, masks, cancelled,
                    (pct, label) -> ui(() -> {
                        progressBar.setProgress(pct);
                        tvStatus.setText(label);
                    }));
            if (cancelled.get()) tmpOut.delete();
            if (!tmpOut.exists() || tmpOut.length() == 0) {
                throw new java.io.IOException("video encode produced no output");
            }
            String name = "blur_" + sanitize(p.name) + "_" + System.currentTimeMillis() + ".mp4";
            Uri uri = MediaUtil.saveVideoToGallery(this, tmpOut, "BlurLite", name);
            exportedUris.add(uri);
            //noinspection ResultOfMethodCallIgnored
            tmpOut.delete();
        } finally {
            for (Bitmap m : masks.values()) if (m != null && !m.isRecycled()) m.recycle();
        }
    }

    private Map<Integer, Bitmap> loadMasksFor(int scope, int w, int h) {
        Map<Integer, Bitmap> out = new HashMap<>();
        for (Models.Track t : p.tracks) {
            if (t.maskFile == null || t.scopeIndex != scope) continue;
            Bitmap m = decodeMaskScaled(t, w, h);
            if (m != null) out.put(t.id, m);
        }
        return out;
    }

    private Map<Integer, Bitmap> loadAllMasks() {
        Map<Integer, Bitmap> out = new HashMap<>();
        for (Models.Track t : p.tracks) {
            if (t.maskFile == null) continue;
            File f = store.maskFile(p, t.maskFile);
            if (!f.exists()) continue;
            Bitmap m = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (m != null) out.put(t.id, m);
        }
        return out;
    }

    private Bitmap decodeMaskScaled(Models.Track t, int w, int h) {
        File f = store.maskFile(p, t.maskFile);
        if (!f.exists()) return null;
        Bitmap decoded = BitmapFactory.decodeFile(f.getAbsolutePath());
        if (decoded == null) return null;
        if (decoded.getWidth() == w && decoded.getHeight() == h) return decoded;
        Bitmap scaled = Bitmap.createScaledBitmap(decoded, w, h, true);
        decoded.recycle();
        return scaled;
    }

    private void loadThumbnail() {
        try {
            ImageView iv = findViewById(R.id.ivThumb);
            // Placeholder icon until the poster loads (or if it is missing).
            iv.setScaleType(ImageView.ScaleType.CENTER);
            iv.setImageResource(p.isVideoProject() ? R.drawable.ic_video : R.drawable.ic_photo);
            iv.setColorFilter(col(R.color.outline));
            File poster = store.posterFile(p);
            if (poster != null && poster.exists()) {
                Bitmap bmp = decodeThumbnail(poster, 240);
                if (bmp != null) {
                    iv.clearColorFilter();
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    iv.setImageBitmap(bmp);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private int col(int id) {
        return getResources().getColor(id, getTheme());
    }

    private Bitmap decodeThumbnail(File file, int targetPx) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            int sample = 1;
            int longest = Math.max(bounds.outWidth, bounds.outHeight);
            while (longest / sample > targetPx * 2) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
        } catch (Exception e) {
            return null;
        }
    }

    private void openInGallery() {
        if (exportedUris.isEmpty()) return;
        Uri uri = exportedUris.get(0);
        String mime = p.isVideoProject() ? "video/mp4" : "image/jpeg";
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, mime);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "No app found to open this file.", Toast.LENGTH_SHORT).show();
        }
    }

    private void shareExported() {
        if (exportedUris.isEmpty()) return;
        Intent intent;
        if (exportedUris.size() == 1) {
            intent = new Intent(Intent.ACTION_SEND);
            intent.setType(p.isVideoProject() ? "video/mp4" : "image/jpeg");
            intent.putExtra(Intent.EXTRA_STREAM, exportedUris.get(0));
        } else {
            intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
            intent.setType("image/jpeg");
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(exportedUris));
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(intent, "Share blurred file"));
    }

    private void maybePromptReview() {
        if (prefs.successfulExports() < 3 || prefs.seen("review_prompted_v1")) return;
        prefs.markSeen("review_prompted_v1");
        new AlertDialog.Builder(this)
                .setTitle("Rate BlurLite?")
                .setMessage("Your blurred exports are staying on this device. Enjoying the app? A rating helps others find it.")
                .setPositiveButton("Rate app", (d, w) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse("market://details?id=" + getPackageName())));
                    } catch (Exception e) {
                        Toast.makeText(this, "Store not available on this device.", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Later", null)
                .show();
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BlurLite:export");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(2 * 60 * 60 * 1000L);
        } catch (Exception ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
    }

    private static String sanitize(String name) {
        String s = name == null ? "file" : name.replaceAll("[^A-Za-z0-9._-]+", "_");
        return s.isEmpty() ? "file" : s;
    }

    private void ui(Runnable r) {
        runOnUiThread(r);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        cancelled.set(true);
        releaseWakeLock();
    }
}
