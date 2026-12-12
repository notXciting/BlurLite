package com.blurify.lite.ui;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.blurify.lite.R;
import com.blurify.lite.core.Models;
import com.blurify.lite.core.NfRect;
import com.blurify.lite.detection.ScanService;
import com.blurify.lite.media.MediaUtil;
import com.blurify.lite.media.VoiceProcessor;
import com.blurify.lite.render.Effects;
import com.blurify.lite.render.Stickers;
import com.blurify.lite.storage.Prefs;
import com.blurify.lite.storage.ProjectStore;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

/**
 * Editor screen. Equivalent surface to the traced editor:
 *   canvas with green/red boxes, tap/drag/resize, double-tap overrides,
 *   scan dialog (faces/plates/people, fast/precise), style panel
 *   (blur/pixelate/BW/solid/emoji, shape, intensity, keep-sharp),
 *   manual boxes + painted masks + reveal eraser, video timeline with
 *   keyframed tracks, batch photo strip, voice changer (video).
 * Preview rendering reuses the export Effects engine, so what you see is
 * what gets exported.
 */
public class EditorActivity extends Activity {
    private static final int[] PALETTE = {
            0xFF000000, 0xFFFFFFFF, 0xFFF44336, 0xFF4CAF50, 0xFF2196F3,
            0xFFFFEB3B, 0xFFE91E63, 0xFF00BCD4, 0xFFFF9800, 0xFF9C27B0,
            0xFF795548, 0xFF607D8B
    };

    private ProjectStore store;
    private Prefs prefs;
    private Models.Project p;
    private String projectId;
    private boolean isVideo;
    private int scopeIndex = 0;
    private long currentTimeMs = 0;

    private EditorView editorView;
    private TextView tvName, tvHint, tvTime;
    private LinearLayout panelContainer, photoStripInner;
    private View timelineRow, photoStrip;
    private View hintRow, sheetHandle;
    private android.widget.ScrollView panelScroll;
    private String currentHintFull = "";
    private int sheetMinPx, sheetMaxPx;
    private boolean sheetExpanded = true;
    private float sheetDownY;
    private int sheetStartH;
    private SeekBar seekTimeline;
    private ImageButton btnPlay;

    private Bitmap baseBitmap;
    private Bitmap previewBitmap;
    private final Map<Integer, Bitmap> maskCache = new java.util.concurrent.ConcurrentHashMap<>();
    private int selectedTrackId = -1;

    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private int renderGen = 0;
    private int loadGen = 0;

    /** Minimum gap between preview renders while a slider is dragged. */
    private static final long LIVE_PREVIEW_INTERVAL_MS = 80L;
    private long livePreviewLastMs;
    private boolean livePreviewPending;

    private final Deque<String> undoStack = new ArrayDeque<>();

    // video playback
    private boolean playing = false;
    private int playGen = 0;
    private final Map<Long, Bitmap> frameCache = new LinkedHashMap<Long, Bitmap>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Bitmap> eldest) {
            return size() > 10;
        }
    };
    private boolean updatingSeek = false;

    // voice
    private VoiceProcessor.SpeechInfo speechInfo;
    private boolean voiceReady = false;
    private MediaPlayer previewPlayer;

    private List<ImageView> stripThumbs = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectId = getIntent().getStringExtra("projectId");
        store = new ProjectStore(this);
        prefs = new Prefs(this);
        try {
            p = store.load(projectId);
        } catch (Exception e) {
            Toast.makeText(this, "This project can't be opened: its file is missing.", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        isVideo = p.isVideoProject();
        setContentView(R.layout.activity_editor);
        UiInsets.apply(this);
        editorView = findViewById(R.id.editorView);
        tvName = findViewById(R.id.tvProjectName);
        tvHint = findViewById(R.id.tvHint);
        hintRow = findViewById(R.id.hintRow);
        sheetHandle = findViewById(R.id.sheetHandle);
        panelScroll = findViewById(R.id.panelScroll);
        android.widget.ImageButton btnHintHelp = findViewById(R.id.btnHintHelp);
        if (btnHintHelp != null) btnHintHelp.setColorFilter(col(R.color.editor_accent));
        android.widget.ImageButton btnBack = findViewById(R.id.btnBack);
        if (btnBack != null) btnBack.setColorFilter(col(R.color.on_surface));
        if (btnHintHelp != null) {
            btnHintHelp.setOnClickListener(v -> {
                if (currentHintFull == null || currentHintFull.isEmpty()) return;
                new AlertDialog.Builder(this)
                        .setTitle("Tip")
                        .setMessage(currentHintFull)
                        .setPositiveButton("Got it", null)
                        .show();
            });
        }
        try { setupSheetDrag(); } catch (Throwable ignored) {}
        // Note: btnBack click listener is registered below via findViewById.
        tvTime = findViewById(R.id.tvTime);
        seekTimeline = findViewById(R.id.seekTimeline);
        timelineRow = findViewById(R.id.timelineRow);
        photoStrip = findViewById(R.id.photoStrip);
        photoStripInner = findViewById(R.id.photoStripInner);
        panelContainer = findViewById(R.id.panelContainer);
        btnPlay = findViewById(R.id.btnPlay);
        if (btnPlay != null) btnPlay.setColorFilter(col(R.color.editor_on_surface));

        tvName.setText(p.name);
        tvName.setOnClickListener(v -> renameDialog());
        findViewById(R.id.btnBack).setOnClickListener(v -> {
            saveProject();
            finish();
        });
        findViewById(R.id.btnExport).setOnClickListener(v -> {
            saveProject();
            Intent i = new Intent(this, ExportActivity.class);
            i.putExtra("projectId", projectId);
            startActivity(i);
        });
        editorView.setListener(editorListener);

        if (isVideo) {
            timelineRow.setVisibility(View.VISIBLE);
            long dur = p.media.get(0).durationMs;
            seekTimeline.setMax((int) Math.min(Integer.MAX_VALUE, dur));
            seekTimeline.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int prog, boolean fromUser) {
                    if (!fromUser || updatingSeek) return;
                    stopPlaying();
                    currentTimeMs = prog;
                    updateTimeLabel();
                    loadFrameAtAsync(prog);
                }
                @Override public void onStartTrackingTouch(SeekBar s) {}
                @Override public void onStopTrackingTouch(SeekBar s) {}
            });
            btnPlay.setOnClickListener(v -> {
                if (playing) stopPlaying();
                else startPlaying();
            });
            updateTimeLabel();
            prepVoiceAnalysis();
        }
        if (p.isBatch()) {
            photoStrip.setVisibility(View.VISIBLE);
            buildPhotoStrip();
        }
        try { buildPanel(); } catch (Throwable t) {
            android.util.Log.e("BlurLiteEditor", "buildPanel failed", t);
        }
        loadBaseAsync();
        maybeShowInitialHint();
    }

    // ---------------- bottom sheet drag (visual only) ----------------

    private void setupSheetDrag() {
        sheetMinPx = dp(118);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        sheetMaxPx = Math.min(dp(400), Math.round(screenH * 0.56f));
        if (panelScroll != null) setSheetHeight(sheetMaxPx);
        if (sheetHandle == null) return;
        sheetHandle.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    sheetDownY = e.getRawY();
                    sheetStartH = panelScroll != null ? panelScroll.getHeight() : sheetMaxPx;
                    if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                case android.view.MotionEvent.ACTION_MOVE: {
                    float dy = sheetDownY - e.getRawY(); // up = expand
                    int nh = Math.max(sheetMinPx, Math.min(sheetMaxPx, sheetStartH + (int) dy));
                    setSheetHeight(nh);
                    return true;
                }
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL: {
                    if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(false);
                    int cur = panelScroll != null ? panelScroll.getHeight() : sheetMaxPx;
                    boolean expand = cur > (sheetMinPx + sheetMaxPx) / 2;
                    sheetExpanded = expand;
                    animateSheetTo(expand ? sheetMaxPx : sheetMinPx);
                    return true;
                }
                default:
                    return false;
            }
        });
    }

    private void setSheetHeight(int h) {
        if (panelScroll == null) return;
        ViewGroup.LayoutParams lp = panelScroll.getLayoutParams();
        if (lp.height != h) {
            lp.height = h;
            panelScroll.setLayoutParams(lp);
        }
    }

    private void animateSheetTo(int target) {
        if (panelScroll == null) return;
        int from = panelScroll.getHeight();
        if (from == target) return;
        android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofInt(from, target);
        anim.setDuration(180);
        anim.addUpdateListener(a -> setSheetHeight((Integer) a.getAnimatedValue()));
        anim.start();
    }

    /** Theme-aware color lookup (light/night tokens). */
    private int col(int resId) {
        return getResources().getColor(resId, getTheme());
    }

    // ---------------- project / media loading ----------------

    private File currentMediaFile() {
        Models.MediaEntry e = p.media.get(isVideo ? 0 : scopeIndex);
        return store.mediaFile(p, e);
    }

    private int regionScope() { return isVideo ? -1 : scopeIndex; }

    private void loadBaseAsync() {
        final int gen = ++loadGen;
        stopPlaying();
        bg.execute(() -> {
            Bitmap bmp;
            if (isVideo) {
                bmp = frameAt(currentTimeMs, 1280);
            } else {
                bmp = MediaUtil.decodePhoto(currentMediaFile(), 2048);
            }
            if (bmp == null) {
                main.post(() -> Toast.makeText(this,
                        "This file couldn't be opened. Please pick another video or photo.",
                        Toast.LENGTH_LONG).show());
                return;
            }
            main.post(() -> {
                if (gen != loadGen) { if (!isVideo) bmp.recycle(); return; }
                setBaseBitmap(bmp);
            });
        });
    }

    private void setBaseBitmap(Bitmap bmp) {
        if (!isVideo && baseBitmap != null && baseBitmap != bmp) baseBitmap.recycle();
        baseBitmap = bmp;
        maskCache.clear();
        editorView.resetTransform();
        renderPreviewAsync();
    }

    /** Frame (cached) at time t, upright, capped. Safe on bg threads. */
    private Bitmap frameAt(long tMs, int maxDim) {
        long key = tMs / 100L;
        synchronized (frameCache) {
            Bitmap hit = frameCache.get(key);
            if (hit != null) return hit;
        }
        Bitmap bmp = MediaUtil.grabFrame(currentMediaFile(), tMs, maxDim);
        if (bmp == null) return null;
        synchronized (frameCache) {
            frameCache.put(key, bmp);
        }
        return bmp;
    }

    private void loadFrameAtAsync(long t) {
        final int gen = ++loadGen;
        bg.execute(() -> {
            Bitmap bmp = frameAt(t, 1280);
            if (bmp == null) return;
            main.post(() -> {
                if (gen != loadGen) return;
                baseBitmap = bmp;
                renderPreviewAsync();
                prefetchAround(t);
            });
        });
    }

    private void prefetchAround(long t) {
        bg.execute(() -> {
            long dur = p.media.get(0).durationMs;
            for (long dt : new long[]{-1000, 1000, -2000, 2000}) {
                long tt = t + dt;
                if (tt < 0 || tt >= dur) continue;
                frameAt(tt, 1280);
            }
        });
    }

    // ---------------- rendering ----------------

    private Map<Integer, Bitmap> scaledMasksFor(int w, int h) {
        Map<Integer, Bitmap> out = new HashMap<>();
        for (Models.Track t : p.tracks) {
            if (t.maskFile == null) continue;
            Bitmap m = maskCache.get(t.id);
            if (m != null && (m.getWidth() != w || m.getHeight() != h)) {
                Bitmap scaled = Bitmap.createScaledBitmap(m, w, h, true);
                maskCache.put(t.id, scaled);
                m = scaled;
            }
            if (m == null) {
                File f = store.maskFile(p, t.maskFile);
                if (!f.exists()) continue;
                Bitmap decoded = BitmapFactory.decodeFile(f.getAbsolutePath());
                if (decoded == null) continue;
                m = (decoded.getWidth() == w && decoded.getHeight() == h)
                        ? decoded : Bitmap.createScaledBitmap(decoded, w, h, true);
                if (m != decoded) decoded.recycle();
                maskCache.put(t.id, m);
            }
            out.put(t.id, m);
        }
        return out;
    }

    private Bitmap renderEffected(Bitmap base, long tMs, int scope) {
        Bitmap copy = base.copy(Bitmap.Config.ARGB_8888, true);
        if (copy == null) return null;
        Map<Integer, Bitmap> masks = scaledMasksFor(base.getWidth(), base.getHeight());
        List<Effects.Region> regions = Effects.regionsFor(p, tMs, scope, masks);
        Effects.apply(copy, p, regions);
        return copy;
    }

    private void renderPreviewAsync() {
        final int gen = ++renderGen;
        final Bitmap base = baseBitmap;
        if (base == null) return;
        final long t = currentTimeMs;
        final int scope = regionScope();
        bg.execute(() -> {
            Bitmap effected = renderEffected(base, t, scope);
            if (effected == null) return;
            main.post(() -> {
                if (gen != renderGen) { effected.recycle(); return; }
                if (previewBitmap != null && previewBitmap != effected) previewBitmap.recycle();
                previewBitmap = effected;
                editorView.setImage(effected);
                updateOverlayBoxes();
            });
        });
    }

    /**
     * Preview refresh for slider drags: coalesced to at most one render per
     * {@link #LIVE_PREVIEW_INTERVAL_MS} and always started with the latest
     * parameter values. Without this, dragging would either show nothing
     * until release or queue a full render for every pixel of movement.
     */
    private void renderPreviewLive() {
        long now = SystemClock.uptimeMillis();
        long delay = LIVE_PREVIEW_INTERVAL_MS - (now - livePreviewLastMs);
        if (delay <= 0) {
            if (livePreviewPending) return; // pending run will pick up this state
            livePreviewLastMs = now;
            renderPreviewAsync();
            return;
        }
        if (livePreviewPending) return;
        livePreviewPending = true;
        main.postDelayed(() -> {
            livePreviewPending = false;
            if (isFinishing() || isDestroyed()) return;
            livePreviewLastMs = SystemClock.uptimeMillis();
            renderPreviewAsync();
        }, delay);
    }

    private void updateOverlayBoxes() {
        List<EditorView.DrawBox> boxes = new ArrayList<>();
        for (Models.Track t : p.tracks) {
            if (t.scopeIndex != regionScope()) continue;
            if (t.hidden) continue;
            if (!t.isActiveAt(currentTimeMs)) continue;
            NfRect r = t.rectAt(currentTimeMs);
            if (r == null) continue;
            Float s = p.trackScales.get(t.id);
            if (s != null) r = r.scaled(s);
            if (t.kind == Models.Kind.FACE && p.faceScale > 0 && p.faceScale != 1f) {
                r = r.scaled(p.faceScale);
            }
            boxes.add(new EditorView.DrawBox(t.id, r, t.selected, t.id == selectedTrackId));
        }
        editorView.setBoxes(boxes);
    }

    // ---------------- editor gestures ----------------

    private final EditorView.Listener editorListener = new EditorView.Listener() {
        @Override public void onTapBox(int trackId) {
            if (trackId < 0) {
                selectedTrackId = -1;
                editorView.invalidate();
                buildPanel();
                return;
            }
            Models.Track track = p.trackById(trackId);
            if (track == null) return;
            if (trackId == selectedTrackId) {
                // Tap a selected box again: toggle the effect (resize/hide
                // controls stay available in the panel below).
                track.selected = !track.selected;
            } else {
                selectedTrackId = trackId;
                if (!track.hidden) track.selected = true;
            }
            saveProject();
            renderPreviewAsync();
            buildPanel();
        }

        @Override public void onBoxMoved(int trackId, NfRect rect) {
            Models.Track track = p.trackById(trackId);
            if (track == null) return;
            pushUndo();
            track.setKeyframe(timeForTrack(track), unapplyScale(track, rect));
            selectedTrackId = trackId; // dragging a box also focuses it for editing
            saveProject();
            renderPreviewAsync();
            buildPanel();
        }

        @Override public void onBoxResized(int trackId, NfRect rect) {
            onBoxMoved(trackId, rect);
        }

        @Override public void onBoxCreated(NfRect rect) {
            pushUndo();
            Models.Track t = new Models.Track();
            t.id = p.nextTrackId();
            t.kind = Models.Kind.MANUAL;
            t.scopeIndex = regionScope();
            t.selected = true;
            t.keyframes.add(new Models.Keyframe(timeForTrack(t), new NfRect(rect)));
            p.tracks.add(t);
            selectedTrackId = t.id;
            saveProject();
            renderPreviewAsync();
            buildPanel();
            Toast.makeText(EditorActivity.this, "Manual box added. Drag to move, drag a corner to resize.",
                    Toast.LENGTH_SHORT).show();
        }

        @Override public void onDoubleTapBox(int trackId) {
            Models.Track track = p.trackById(trackId);
            if (track == null) return;
            selectedTrackId = trackId;
            showBoxOverrideDialog(track);
            buildPanel();
        }

        @Override public void onStrokeFinished(Models.Stroke stroke) {
            handleStroke(stroke);
        }
    };

    private long timeForTrack(Models.Track t) {
        return isVideo ? currentTimeMs : 0L;
    }

    private NfRect unapplyScale(Models.Track track, NfRect scaled) {
        float factor = 1f;
        Float s = p.trackScales.get(track.id);
        if (s != null && s != 0f) factor *= s;
        if (track.kind == Models.Kind.FACE && p.faceScale > 0) factor *= p.faceScale;
        if (factor == 1f) return new NfRect(scaled);
        return scaled.scaled(1f / factor);
    }

    private void handleStroke(Models.Stroke stroke) {
        if (baseBitmap == null) return;
        int mode = editorView.getPaintMode();
        if (mode == EditorView.PAINT_REVEAL) {
            Models.Track track = p.trackById(selectedTrackId);
            if (track == null) {
                Toast.makeText(this, "Select a box first, then paint over the area to uncover.",
                        Toast.LENGTH_LONG).show();
                return;
            }
            pushUndo();
            try {
                ensureMask(track);
            } catch (Exception e) {
                Toast.makeText(this, "Could not prepare this area.", Toast.LENGTH_SHORT).show();
                return;
            }
            List<Models.Stroke> list = p.revealStrokes.computeIfAbsent(track.id, k -> new ArrayList<>());
            list.add(stroke);
            saveProject();
            renderPreviewAsync();
        } else if (mode == EditorView.PAINT_HIDE) {
            pushUndo();
            Models.Track track = p.trackById(selectedTrackId);
            if (track == null || track.kind != Models.Kind.MANUAL) {
                // Start a new painted manual track from the stroke bounds.
                NfRect bounds = strokeBounds(stroke);
                track = new Models.Track();
                track.id = p.nextTrackId();
                track.kind = Models.Kind.MANUAL;
                track.scopeIndex = regionScope();
                track.selected = true;
                track.keyframes.add(new Models.Keyframe(timeForTrack(track), bounds));
                p.tracks.add(track);
                selectedTrackId = track.id;
            }
            List<Models.Stroke> list = p.paintStrokes.computeIfAbsent(track.id, k -> new ArrayList<>());
            list.add(stroke);
            try {
                regeneratePaintedMask(track);
            } catch (Exception e) {
                Toast.makeText(this, "Could not save the painted area.", Toast.LENGTH_SHORT).show();
                return;
            }
            saveProject();
            renderPreviewAsync();
            buildPanel();
        }
    }

    private NfRect strokeBounds(Models.Stroke s) {
        float minX = 2, minY = 2, maxX = -1, maxY = -1;
        for (int i = 0; i + 1 < s.xy.size(); i += 2) {
            minX = Math.min(minX, s.xy.get(i)); maxX = Math.max(maxX, s.xy.get(i));
            minY = Math.min(minY, s.xy.get(i + 1)); maxY = Math.max(maxY, s.xy.get(i + 1));
        }
        NfRect r = new NfRect(minX, minY, maxX, maxY).expanded(0.15f);
        if (!r.isValid() || maxX < 0) r = new NfRect(0.4f, 0.4f, 0.6f, 0.6f);
        return r;
    }

    // ---------------- masks ----------------

    private void saveMaskPng(Models.Track track, Bitmap bmp) throws Exception {
        String name = "mask_" + track.id + ".png";
        File f = store.maskFile(p, name);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
        }
        track.maskFile = name;
        // Deliberately not cached here: the mask may be at detection size;
        // scaledMasksFor() scales to the frame size on load and caches that.
    }

    private void ensureMask(Models.Track track) throws Exception {
        if (track.maskFile != null) {
            File f = store.maskFile(p, track.maskFile);
            if (f.exists()) return;
        }
        int w = baseBitmap.getWidth(), h = baseBitmap.getHeight();
        Bitmap mask = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(mask);
        Paint paint = new Paint();
        paint.setColor(0xFFFFFFFF);
        paint.setAntiAlias(true);
        NfRect r = track.rectAt(isVideo ? currentTimeMs : 0);
        if (r != null && (!p.paintStrokes.containsKey(track.id))) {
            RectF rf = new RectF(r.l * w, r.t * h, r.r * w, r.b * h);
            if (p.maskShape == Models.MaskShape.OVAL) c.drawOval(rf, paint);
            else c.drawRect(rf, paint);
        }
        // If this track already has painted strokes, rebuild from them.
        List<Models.Stroke> painted = p.paintStrokes.get(track.id);
        if (painted != null) drawStrokes(c, painted, w, h, paint);
        saveMaskPng(track, mask);
    }

    private void regeneratePaintedMask(Models.Track track) throws Exception {
        int w = baseBitmap.getWidth(), h = baseBitmap.getHeight();
        Bitmap old = maskCache.remove(track.id);
        if (old != null && !old.isRecycled()) old.recycle();
        Bitmap mask = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(mask);
        Paint paint = new Paint();
        paint.setColor(0xFFFFFFFF);
        paint.setAntiAlias(true);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStyle(Paint.Style.STROKE);
        List<Models.Stroke> painted = p.paintStrokes.get(track.id);
        if (painted != null) drawStrokes(c, painted, w, h, paint);
        saveMaskPng(track, mask);
    }

    private void drawStrokes(Canvas c, List<Models.Stroke> strokes, int w, int h, Paint paint) {
        for (Models.Stroke s : strokes) {
            paint.setStrokeWidth(Math.max(1f, s.radius * w * 2f));
            c.drawPath(Effects.strokePath(s, w, h), paint);
        }
    }

    // ---------------- undo / save ----------------

    private void pushUndo() {
        try {
            String json = ProjectStore.toJson(p).toString();
            if (undoStack.size() >= 25) undoStack.pollFirst();
            undoStack.addLast(json);
        } catch (Exception ignored) {}
    }

    private void undo() {
        if (undoStack.isEmpty()) {
            Toast.makeText(this, "Nothing to undo.", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            String json = undoStack.pollLast();
            Models.Project restored = ProjectStore.fromJson(new JSONObject(json));
            p = restored;
            selectedTrackId = -1;
            maskCache.clear();
            saveProject();
            renderPreviewAsync();
            buildPanel();
            tvName.setText(p.name);
        } catch (Exception e) {
            Toast.makeText(this, "Undo failed.", Toast.LENGTH_SHORT).show();
        }
    }

    private void saveProject() {
        final Models.Project snapshot = p;
        // Remember style settings so new projects start with them.
        try { prefs.saveStyleDefaults(snapshot); } catch (Exception ignored) {}
        bg.execute(() -> {
            try { store.save(snapshot); } catch (Exception ignored) {}
        });
    }

    // ---------------- hint bar ----------------

    private void maybeShowInitialHint() {
        boolean hasAuto = false;
        for (Models.Track t : p.tracks) {
            if (t.kind != Models.Kind.MANUAL) hasAuto = true;
        }
        if (!hasAuto && p.tracks.isEmpty() && !prefs.seen("editor_tour_v1")) {
            showHint("Tap Scan to find faces — or Add a box to mark areas by hand.",
                    "Tap Scan to find faces and license plates. You'll pick which ones to hide, "
                            + "and it runs entirely on your device. Or tap “Add a box” to mark areas by hand. "
                            + "Tap the hint to dismiss it.");
            tvHint.setOnClickListener(v -> {
                if (hintRow != null) hintRow.setVisibility(View.GONE);
                prefs.markSeen("editor_tour_v1");
            });
        }
    }

    private void maybeShowFaceHint() {
        if (prefs.seen("has_seen_face_selection_hint")) return;
        showHint("Green = found · Red = will blur. Tap Select all or individual boxes.",
                "Detected faces are shown with green boxes (selected ones turn red). "
                        + "Tap Select all to blur everything, or tap individual boxes to choose. "
                        + "Tap a selected box again to resize, hide or un-blur it. Tap the hint to dismiss it.");
        tvHint.setOnClickListener(v -> {
            if (hintRow != null) hintRow.setVisibility(View.GONE);
            prefs.markSeen("has_seen_face_selection_hint");
        });
    }

    private void showHint(String shortText, String fullText) {
        if (hintRow == null || tvHint == null) return;
        tvHint.setText(shortText);
        currentHintFull = fullText;
        hintRow.setVisibility(View.VISIBLE);
    }

    // ---------------- panel ----------------

    private void buildPanel() {
        if (panelContainer == null) return;
        int keepScroll = panelScroll != null ? panelScroll.getScrollY() : 0;
        panelContainer.removeAllViews();

        buildPanelHeader();

        // ---------- Detection ----------
        int autoInScope = 0, autoUnselected = 0, autoSelected = 0;
        for (Models.Track t : p.tracks) {
            if (t.kind == Models.Kind.MANUAL || t.scopeIndex != regionScope()) continue;
            autoInScope++;
            if (t.selected) autoSelected++; else autoUnselected++;
        }

        addLabel("Detection");
        LinearLayout detectCard = newCard();

        LinearLayout detectTop = new LinearLayout(this);
        detectTop.setOrientation(LinearLayout.HORIZONTAL);
        detectTop.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout detectText = new LinearLayout(this);
        detectText.setOrientation(LinearLayout.VERTICAL);
        detectText.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView detectTitle = new TextView(this);
        detectTitle.setText(autoInScope == 0 ? "Nothing detected yet" : countLabel());
        detectTitle.setTextSize(14);
        detectTitle.setTypeface(detectTitle.getTypeface(), android.graphics.Typeface.BOLD);
        detectTitle.setTextColor(col(R.color.on_surface));
        detectText.addView(detectTitle);

        TextView detectSub = new TextView(this);
        detectSub.setText(autoInScope == 0
                ? "Scan to find faces and license plates."
                : (isVideo ? "Tap Scan to check this frame again."
                           : "Tap Scan to check this image again."));
        detectSub.setTextSize(12);
        detectSub.setTextColor(col(R.color.on_surface_variant));
        LinearLayout.LayoutParams detectSubLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        detectSubLp.topMargin = dp(2);
        detectSub.setLayoutParams(detectSubLp);
        detectText.addView(detectSub);
        detectTop.addView(detectText);

        Button btnScan = new Button(this);
        btnScan.setText("Scan");
        btnScan.setAllCaps(false);
        styleChip(btnScan, true);
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scanLp.leftMargin = dp(12);
        btnScan.setLayoutParams(scanLp);
        btnScan.setOnClickListener(v -> showScanDialog());
        detectTop.addView(btnScan);
        detectCard.addView(detectTop);

        if (autoInScope > 0) {
            detectCard.addView(dividerView());

            LinearLayout selectRow = new LinearLayout(this);
            selectRow.setOrientation(LinearLayout.HORIZONTAL);
            selectRow.setGravity(Gravity.CENTER_VERTICAL);

            Button btnSelectAll = new Button(this);
            btnSelectAll.setText("Select all");
            btnSelectAll.setAllCaps(false);
            btnSelectAll.setEnabled(autoUnselected > 0);
            styleChip(btnSelectAll, true);
            btnSelectAll.setOnClickListener(v -> {
                pushUndo();
                for (Models.Track t : p.tracks) {
                    if (t.kind != Models.Kind.MANUAL && t.scopeIndex == regionScope()) {
                        t.selected = true;
                        t.hidden = false;
                    }
                }
                saveProject();
                renderPreviewAsync();
                buildPanel();
            });
            selectRow.addView(btnSelectAll);

            Button btnClear = new Button(this);
            btnClear.setText("Clear");
            btnClear.setAllCaps(false);
            btnClear.setEnabled(autoSelected > 0);
            styleChip(btnClear, false);
            btnClear.setOnClickListener(v -> {
                pushUndo();
                for (Models.Track t : p.tracks) {
                    if (t.kind != Models.Kind.MANUAL && t.scopeIndex == regionScope()) {
                        t.selected = false;
                    }
                }
                saveProject();
                renderPreviewAsync();
                buildPanel();
            });
            selectRow.addView(btnClear);

            Button btnFaces = new Button(this);
            btnFaces.setText("Faces…");
            btnFaces.setAllCaps(false);
            styleChip(btnFaces, false);
            btnFaces.setOnClickListener(v -> showFacePicker(false));
            selectRow.addView(btnFaces);
            detectCard.addView(selectRow);

            TextView selectHint = new TextView(this);
            selectHint.setText(autoUnselected > 0
                    ? "Tap any box on the image to choose exactly what to hide."
                    : "Everything detected is selected.");
            selectHint.setTextSize(12);
            selectHint.setTextColor(col(R.color.on_surface_variant));
            selectHint.setLineSpacing(0, 1.15f);
            LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hintLp.topMargin = dp(10);
            selectHint.setLayoutParams(hintLp);
            detectCard.addView(selectHint);
        }
        addCard(detectCard);

        // ---------- Style ----------
        addLabel("Style");
        LinearLayout styleCard = newCard();

        styleCard.addView(fieldLabel("Effect"));
        String[] styleLabels = {"Blur", "Pixelate", "B/W", "Color", "Emoji"};
        Models.EffectStyle[] styles = Models.EffectStyle.values();
        View styleGrid = segmentGrid(styleLabels, p.effectStyle.ordinal(), idx -> {
            pushUndo();
            p.effectStyle = styles[idx];
            saveProject();
            renderPreviewAsync();
            buildPanel();
        });
        LinearLayout.LayoutParams styleGridLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        styleGridLp.topMargin = dp(6);
        styleGrid.setLayoutParams(styleGridLp);
        styleCard.addView(styleGrid);

        TextView shapeLabel = fieldLabel("Shape");
        LinearLayout.LayoutParams shapeLabelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shapeLabelLp.topMargin = dp(14);
        shapeLabel.setLayoutParams(shapeLabelLp);
        styleCard.addView(shapeLabel);

        LinearLayout shapeRow = new LinearLayout(this);
        shapeRow.setOrientation(LinearLayout.HORIZONTAL);
        shapeRow.addView(chipRow(new String[]{"Rectangle", "Oval"}, p.maskShape.ordinal(), idx -> {
            pushUndo();
            p.maskShape = Models.MaskShape.values()[idx];
            saveProject();
            renderPreviewAsync();
            buildPanel();
        }));
        LinearLayout.LayoutParams shapeRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shapeRowLp.topMargin = dp(6);
        shapeRow.setLayoutParams(shapeRowLp);
        styleCard.addView(shapeRow);

        if (p.effectStyle == Models.EffectStyle.SOLID) {
            styleCard.addView(dividerView());
            styleCard.addView(fieldLabel("Color"));
            View colors = colorGrid(p.solidColor, color -> {
                pushUndo();
                p.solidColor = color;
                saveProject();
                renderPreviewAsync();
                buildPanel();
            });
            LinearLayout.LayoutParams colorsLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            colorsLp.topMargin = dp(10);
            colors.setLayoutParams(colorsLp);
            styleCard.addView(colors);
        }
        if (p.effectStyle == Models.EffectStyle.EMOJI) {
            styleCard.addView(dividerView());
            styleCard.addView(fieldLabel("Emoji"));
            View emojis = emojiGrid(p.emoji, emoji -> {
                pushUndo();
                p.emoji = emoji;
                saveProject();
                renderPreviewAsync();
                buildPanel();
            });
            LinearLayout.LayoutParams emojiLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            emojiLp.topMargin = dp(10);
            emojis.setLayoutParams(emojiLp);
            styleCard.addView(emojis);
        }
        addCard(styleCard);

        // ---------- Adjust ----------
        addLabel("Adjust");
        LinearLayout adjustCard = newCard();
        adjustCard.addView(sliderBlock(
                "Blur intensity",
                "How strongly detected areas are hidden.",
                0, 100, Math.round(p.intensity * 100),
                v -> v + "%",
                v -> p.intensity = v / 100f,
                this::pushUndo,
                () -> {
                    saveProject();
                    renderPreviewAsync();
                },
                this::renderPreviewLive));
        adjustCard.addView(dividerView());
        adjustCard.addView(sliderBlock(
                "Face size",
                "Scale the blur area around every detected face.",
                40, 200, Math.round(p.faceScale * 100),
                v -> v + "%",
                v -> p.faceScale = v / 100f,
                this::pushUndo,
                () -> {
                    saveProject();
                    updateOverlayBoxes();
                    renderPreviewAsync();
                },
                () -> {
                    updateOverlayBoxes();
                    renderPreviewLive();
                }));
        addCard(adjustCard);

        LinearLayout sharpCard = newCard();
        sharpCard.addView(switchRow(
                "Keep selected sharp",
                "Blur everything except the selected boxes.",
                p.keepSelectedSharp,
                checked -> {
                    pushUndo();
                    p.keepSelectedSharp = checked;
                    saveProject();
                    renderPreviewAsync();
                    Toast.makeText(this, "Keep selected sharp: everything except the selected boxes is hidden.",
                            Toast.LENGTH_SHORT).show();
                }));
        LinearLayout.LayoutParams sharpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sharpLp.topMargin = dp(8);
        sharpCard.setLayoutParams(sharpLp);
        panelContainer.addView(sharpCard);

        // ---------- Selected box ----------
        Models.Track selected = p.trackById(selectedTrackId);
        if (selected != null) {
            addLabel("Selected box (" + kindLabel(selected.kind) + ")");
            LinearLayout boxCard = newCard();

            LinearLayout boxActions = new LinearLayout(this);
            boxActions.setOrientation(LinearLayout.HORIZONTAL);
            boxActions.setGravity(Gravity.CENTER_VERTICAL);

            Button btnShowHide = new Button(this);
            btnShowHide.setText(selected.hidden ? "Show" : "Hide");
            btnShowHide.setAllCaps(false);
            styleChip(btnShowHide, false);
            btnShowHide.setPadding(dp(12), dp(6), dp(12), dp(6));
            btnShowHide.setOnClickListener(v -> {
                pushUndo();
                selected.hidden = !selected.hidden;
                if (!selected.hidden) selected.selected = true;
                saveProject();
                renderPreviewAsync();
                buildPanel();
            });
            boxActions.addView(btnShowHide);

            Button btnDelete = new Button(this);
            btnDelete.setText("Delete box");
            btnDelete.setAllCaps(false);
            styleChip(btnDelete, false);
            btnDelete.setPadding(dp(12), dp(6), dp(12), dp(6));
            GradientDrawable danger = new GradientDrawable();
            danger.setCornerRadius(dp(12));
            danger.setColor(col(R.color.surface));
            danger.setStroke(dp(1), col(R.color.error));
            btnDelete.setBackground(danger);
            btnDelete.setTextColor(col(R.color.error));
            btnDelete.setOnClickListener(v -> confirmDeleteTrack(selected));
            boxActions.addView(btnDelete);

            Button btnOverride = new Button(this);
            btnOverride.setText("Color / emoji");
            btnOverride.setAllCaps(false);
            styleChip(btnOverride, false);
            btnOverride.setPadding(dp(12), dp(6), dp(12), dp(6));
            btnOverride.setOnClickListener(v -> showBoxOverrideDialog(selected));
            boxActions.addView(btnOverride);
            boxCard.addView(boxActions);

            boxCard.addView(dividerView());
            boxCard.addView(sliderBlock(
                    "Box size",
                    "Resize just this box.",
                    0, 200, Math.round(p.trackScales.getOrDefault(selected.id, 1f) * 100),
                    v -> v + "%",
                    v -> p.trackScales.put(selected.id, v / 100f),
                    this::pushUndo,
                    () -> {
                        saveProject();
                        renderPreviewAsync();
                        updateOverlayBoxes();
                    }));

            TextView hint = new TextView(this);
            hint.setText("Drag to move · drag a corner to resize · double-tap for its own color or emoji.");
            hint.setTextSize(12);
            hint.setTextColor(col(R.color.on_surface_variant));
            hint.setLineSpacing(0, 1.15f);
            LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hintLp.topMargin = dp(12);
            hint.setLayoutParams(hintLp);
            boxCard.addView(hint);
            addCard(boxCard);
        }

        // ---------- Manual areas ----------
        addLabel("Manual areas");
        LinearLayout manualCard = newCard();

        TextView manualHint = new TextView(this);
        manualHint.setText("Add boxes for anything Scan missed, or paint directly to hide and uncover areas.");
        manualHint.setTextSize(12);
        manualHint.setTextColor(col(R.color.on_surface_variant));
        manualHint.setLineSpacing(0, 1.15f);
        manualCard.addView(manualHint);

        List<Button> manualTools = new ArrayList<>();
        Button btnAdd = toolTile("Add a box", R.drawable.ic_add_box, editorView.isCreateMode());
        btnAdd.setOnClickListener(v -> {
            editorView.setCreateMode(!editorView.isCreateMode());
            buildPanel();
            if (editorView.isCreateMode()) {
                Toast.makeText(this, "Drag on the image to draw a box.", Toast.LENGTH_SHORT).show();
            }
        });
        manualTools.add(btnAdd);

        Button btnPaintHide = toolTile("Paint to hide", R.drawable.ic_brush,
                editorView.getPaintMode() == EditorView.PAINT_HIDE);
        btnPaintHide.setOnClickListener(v -> {
            editorView.setPaintMode(editorView.getPaintMode() == EditorView.PAINT_HIDE
                    ? EditorView.PAINT_NONE : EditorView.PAINT_HIDE);
            buildPanel();
            if (editorView.getPaintMode() == EditorView.PAINT_HIDE) {
                Toast.makeText(this, "Paint over what should also be hidden. Pinch to zoom.",
                        Toast.LENGTH_LONG).show();
            }
        });
        manualTools.add(btnPaintHide);

        Button btnReveal = toolTile("Eraser", R.drawable.ic_eraser,
                editorView.getPaintMode() == EditorView.PAINT_REVEAL);
        btnReveal.setOnClickListener(v -> {
            editorView.setPaintMode(editorView.getPaintMode() == EditorView.PAINT_REVEAL
                    ? EditorView.PAINT_NONE : EditorView.PAINT_REVEAL);
            buildPanel();
            if (editorView.getPaintMode() == EditorView.PAINT_REVEAL) {
                Toast.makeText(this, "Paint over the area to uncover. Pinch to zoom.",
                        Toast.LENGTH_LONG).show();
            }
        });
        manualTools.add(btnReveal);

        if (isVideo) {
            Button btnNewTrack = toolTile("New track", R.drawable.ic_track_add, false);
            btnNewTrack.setOnClickListener(v -> {
                pushUndo();
                Models.Track t = new Models.Track();
                t.id = p.nextTrackId();
                t.kind = Models.Kind.MANUAL;
                t.scopeIndex = -1;
                t.selected = true;
                t.keyframes.add(new Models.Keyframe(currentTimeMs,
                        new NfRect(0.4f, 0.4f, 0.6f, 0.6f)));
                p.tracks.add(t);
                selectedTrackId = t.id;
                saveProject();
                renderPreviewAsync();
                buildPanel();
                Toast.makeText(this, "New track at " + formatTime(currentTimeMs)
                        + ". Scrub and drag the box to add more, or remove this frame's keyframe via Delete.",
                        Toast.LENGTH_LONG).show();
            });
            manualTools.add(btnNewTrack);
        }

        LinearLayout.LayoutParams toolsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toolsLp.topMargin = dp(12);
        View toolsGrid = toolGrid(manualTools);
        toolsGrid.setLayoutParams(toolsLp);
        manualCard.addView(toolsGrid);

        if (editorView.getPaintMode() != EditorView.PAINT_NONE) {
            manualCard.addView(dividerView());
            manualCard.addView(sliderBlock(
                    "Brush size",
                    "How wide the brush paints.",
                    0, 100, 50,
                    v -> v + "%",
                    v -> editorView.setBrushRadiusNorm(0.008f + v / 100f * 0.09f),
                    () -> {},
                    () -> {}));
            editorView.setBrushRadiusNorm(0.008f + 0.5f * 0.09f);
        }
        addCard(manualCard);

        if (isVideo) buildVoicePanel();

        if (panelScroll != null) panelScroll.post(() -> panelScroll.scrollTo(0, keepScroll));
    }

    private void buildPanelHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(this);
        title.setText(isVideo ? "Video settings" : "Image settings");
        title.setTextSize(17);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setTextColor(col(R.color.on_surface));
        titleCol.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Changes are saved automatically");
        subtitle.setTextSize(12);
        subtitle.setTextColor(col(R.color.on_surface_variant));
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(1);
        subtitle.setLayoutParams(subLp);
        titleCol.addView(subtitle);

        Button btnUndo = new Button(this);
        btnUndo.setText("Undo");
        btnUndo.setAllCaps(false);
        btnUndo.setTextSize(12);
        btnUndo.setTextColor(col(R.color.primary));
        btnUndo.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_undo, 0, 0, 0);
        btnUndo.setCompoundDrawableTintList(ColorStateList.valueOf(col(R.color.primary)));
        btnUndo.setMinHeight(dp(48));
        btnUndo.setPadding(dp(10), 0, dp(10), 0);
        GradientDrawable undoMask = new GradientDrawable();
        undoMask.setCornerRadius(dp(12));
        undoMask.setColor(Color.WHITE);
        btnUndo.setBackground(new RippleDrawable(
                ColorStateList.valueOf(col(R.color.ripple)), null, undoMask));
        btnUndo.setOnClickListener(v -> undo());
        header.addView(titleCol);
        header.addView(btnUndo);
        panelContainer.addView(header);
    }

    private void buildVoicePanel() {
        addLabel("Voice");
        LinearLayout voiceCard = newCard();

        TextView hint = new TextView(this);
        hint.setText("Disguise the voice so it can't be recognized. Applied to the whole video on export.");
        hint.setTextSize(12);
        hint.setTextColor(col(R.color.on_surface_variant));
        hint.setLineSpacing(0, 1.15f);
        voiceCard.addView(hint);

        String[] labels = {"Off", "Deep", "High", "Robot", "Custom"};
        View voiceGrid = segmentGrid(labels, p.voiceEffect.ordinal(), idx -> {
            pushUndo();
            p.voiceEffect = Models.VoiceEffect.values()[idx];
            saveProject();
            buildPanel();
        });
        LinearLayout.LayoutParams voiceGridLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        voiceGridLp.topMargin = dp(12);
        voiceGrid.setLayoutParams(voiceGridLp);
        voiceCard.addView(voiceGrid);

        if (p.voiceEffect == Models.VoiceEffect.CUSTOM) {
            voiceCard.addView(dividerView());
            voiceCard.addView(sliderBlock(
                    "Pitch",
                    "Lower or raise the voice.",
                    0, 2400, Math.round(p.voicePitchCents) + 1200,
                    v -> String.format(java.util.Locale.US, "%+d¢", v - 1200),
                    v -> p.voicePitchCents = v - 1200,
                    this::pushUndo,
                    this::saveProject));
            voiceCard.addView(dividerView());
            voiceCard.addView(switchRow(
                    "Robotic",
                    "Add a metallic, machine-like edge.",
                    p.voiceRobotic,
                    checked -> {
                        pushUndo();
                        p.voiceRobotic = checked;
                        saveProject();
                    }));
        }

        Button btnPreview = new Button(this);
        btnPreview.setText("Preview voice");
        btnPreview.setAllCaps(false);
        styleTonalButton(btnPreview);
        LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        previewLp.topMargin = dp(14);
        btnPreview.setLayoutParams(previewLp);
        btnPreview.setOnClickListener(v -> previewVoice());
        voiceCard.addView(btnPreview);

        TextView status = new TextView(this);
        if (!voiceReady) status.setText("Analyzing audio…");
        else if (speechInfo != null && !speechInfo.hasSpeech) status.setText("No speech found in this video's audio.");
        else status.setText("Speech found — preview the disguised voice before exporting.");
        status.setTextSize(12);
        status.setTextColor(col(R.color.on_surface_variant));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = dp(8);
        status.setLayoutParams(statusLp);
        voiceCard.addView(status);
        addCard(voiceCard);
    }

    // ---------------- settings-sheet components ----------------

    private LinearLayout newCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        return card;
    }

    private void addCard(View card) {
        card.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panelContainer.addView(card);
    }

    private View dividerView() {
        View divider = new View(this);
        divider.setBackgroundColor(col(R.color.outline_variant));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(14);
        lp.bottomMargin = dp(14);
        divider.setLayoutParams(lp);
        return divider;
    }

    private TextView fieldLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
        tv.setTextColor(col(R.color.on_surface_variant));
        tv.setLetterSpacing(0.02f);
        return tv;
    }

    /**
     * One slider: label + live value on top, full-width seek bar below.
     * The old inline label/seek/value row squeezed the track on narrow screens.
     */
    private View sliderBlock(String label, String helper, int min, int max, int progress,
                             java.util.function.IntFunction<String> format,
                             java.util.function.IntConsumer onValue,
                             Runnable onStart, Runnable onStop) {
        return sliderBlock(label, helper, min, max, progress, format, onValue,
                onStart, onStop, null);
    }

    /**
     * @param onLive called for every user movement, in addition to
     *        {@code onValue}. Use it for an immediate, throttled preview.
     */
    private View sliderBlock(String label, String helper, int min, int max, int progress,
                             java.util.function.IntFunction<String> format,
                             java.util.function.IntConsumer onValue,
                             Runnable onStart, Runnable onStop, Runnable onLive) {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText(label);
        title.setTextSize(14);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setTextColor(col(R.color.on_surface));
        title.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        top.addView(title);

        TextView value = new TextView(this);
        value.setText(format.apply(progress));
        value.setTextSize(12);
        value.setTypeface(value.getTypeface(), android.graphics.Typeface.BOLD);
        value.setTextColor(col(R.color.on_primary_container));
        value.setBackgroundResource(R.drawable.bg_value_badge);
        value.setPadding(dp(10), dp(4), dp(10), dp(4));
        top.addView(value);
        block.addView(top);

        if (helper != null && !helper.isEmpty()) {
            TextView sub = new TextView(this);
            sub.setText(helper);
            sub.setTextSize(12);
            sub.setTextColor(col(R.color.on_surface_variant));
            sub.setLineSpacing(0, 1.15f);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = dp(2);
            sub.setLayoutParams(subLp);
            block.addView(sub);
        }

        SeekBar seek = new SeekBar(this);
        LinearLayout.LayoutParams seekLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        seekLp.topMargin = dp(4);
        seek.setLayoutParams(seekLp);
        seek.setMinimumHeight(dp(48));
        seek.setMax(max);
        if (min > 0) seek.setMin(min);
        seek.setProgress(progress);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int prog, boolean fromUser) {
                value.setText(format.apply(prog));
                onValue.accept(prog);
                if (fromUser && onLive != null) onLive.run();
            }
            @Override public void onStartTrackingTouch(SeekBar s) { onStart.run(); }
            @Override public void onStopTrackingTouch(SeekBar s) { onStop.run(); }
        });
        block.addView(seek);
        return block;
    }

    /** Title + supporting line on the left, switch on the right; whole row toggles. */
    private View switchRow(String titleText, String helper, boolean checked,
                           java.util.function.Consumer<Boolean> onChanged) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(48));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextSize(14);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setTextColor(col(R.color.on_surface));
        col.addView(title);

        if (helper != null && !helper.isEmpty()) {
            TextView sub = new TextView(this);
            sub.setText(helper);
            sub.setTextSize(12);
            sub.setTextColor(col(R.color.on_surface_variant));
            sub.setLineSpacing(0, 1.15f);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = dp(2);
            sub.setLayoutParams(subLp);
            col.addView(sub);
        }
        row.addView(col);

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setShowText(false);
        sw.setMinHeight(dp(48));
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.leftMargin = dp(12);
        sw.setLayoutParams(swLp);
        sw.setOnCheckedChangeListener((b, value) -> onChanged.accept(value));
        row.addView(sw);
        row.setOnClickListener(v -> sw.setChecked(!sw.isChecked()));
        return row;
    }

    private String countLabel() {
        int detected = 0, selected = 0;
        for (Models.Track t : p.tracks) {
            if (t.scopeIndex != regionScope() || t.kind == Models.Kind.MANUAL) continue;
            detected++;
            if (t.selected && !t.hidden) selected++;
        }
        String noun = detected == 1 ? "area detected" : "areas detected";
        String sel = selected == 1 ? "1 selected" : selected + " selected";
        return detected + " " + noun + " · " + sel;
    }

    static String plural(int n, String one, String many) {
        return n == 1 ? n + " " + one : n + " " + many;
    }

    private static String kindLabel(Models.Kind k) {
        switch (k) {
            case FACE: return "face";
            case PLATE: return "license plate";
            case PERSON: return "person";
            default: return "manual";
        }
    }

    /** Small uppercase section eyebrow used to group the settings cards. */
    private void addLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text.toUpperCase(java.util.Locale.US));
        tv.setTextSize(11);
        tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
        tv.setLetterSpacing(0.12f);
        tv.setTextColor(col(R.color.on_surface_variant));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(panelContainer.getChildCount() == 0 ? 4 : 20);
        lp.bottomMargin = dp(8);
        tv.setLayoutParams(lp);
        panelContainer.addView(tv);
    }

    /** Segmented control: equal-width segments for up to 3 options (Shape,
     *  voice), horizontally scrollable row for longer ones (Effect). */
    private View chipRow(String[] labels, int selectedIdx, IntConsumer onPick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackgroundResource(R.drawable.bg_segment_container);
        row.setPadding(dp(4), dp(4), dp(4), dp(4));
        boolean equalWidth = labels.length <= 3;
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            Button b = new Button(this);
            b.setText(labels[i]);
            b.setAllCaps(false);
            b.setTextSize(14);
            b.setMinHeight(dp(48));
            boolean selected = idx == selectedIdx;
            b.setBackgroundResource(selected
                    ? R.drawable.bg_segment_selected : R.drawable.bg_segment_unselected);
            b.setTextColor(selected ? col(R.color.on_primary) : col(R.color.on_surface_variant));
            if (equalWidth) {
                b.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));
            } else {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
                lp.rightMargin = dp(2);
                b.setLayoutParams(lp);
                b.setMinWidth(dp(76));
                b.setPadding(dp(12), 0, dp(12), 0);
            }
            b.setOnClickListener(v -> onPick.accept(idx));
            row.addView(b);
        }
        if (equalWidth) {
            row.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return row;
        }
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.addView(row);
        return hsv;
    }

    /** Segmented grid: 3 equal options per row; a final pair is centered. */
    private View segmentGrid(String[] labels, int selectedIdx, IntConsumer onPick) {
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setBackgroundResource(R.drawable.bg_segment_container);
        grid.setPadding(dp(4), dp(4), dp(4), dp(4));

        for (int start = 0; start < labels.length; start += 3) {
            int count = Math.min(3, labels.length - start);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (start > 0) rowLp.topMargin = dp(4);
            row.setLayoutParams(rowLp);

            if (count == 2) row.addView(segmentSpacer());
            for (int i = start; i < start + count; i++) {
                final int idx = i;
                Button b = new Button(this);
                b.setText(labels[i]);
                b.setAllCaps(false);
                b.setTextSize(14);
                b.setMinWidth(0);
                b.setMinHeight(0);
                b.setPadding(dp(4), 0, dp(4), 0);
                b.setStateListAnimator(null);
                boolean selected = idx == selectedIdx;
                b.setBackgroundResource(selected
                        ? R.drawable.bg_segment_selected : R.drawable.bg_segment_unselected);
                b.setTextColor(selected
                        ? col(R.color.on_primary) : col(R.color.on_surface_variant));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
                lp.leftMargin = dp(2);
                lp.rightMargin = dp(2);
                b.setLayoutParams(lp);
                b.setOnClickListener(v -> onPick.accept(idx));
                row.addView(b);
            }
            if (count == 2) row.addView(segmentSpacer());
            grid.addView(row);
        }
        return grid;
    }

    private View segmentSpacer() {
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 0.5f));
        return spacer;
    }

    /** Flat tool tile: icon above a short label, no elevation or shadow. */
    private Button toolTile(String text, int iconRes, boolean on) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setTypeface(b.getTypeface(), android.graphics.Typeface.BOLD);
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        b.setCompoundDrawablesWithIntrinsicBounds(0, iconRes, 0, 0);
        b.setCompoundDrawablePadding(dp(5));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(4), dp(6), dp(4), dp(6));
        b.setStateListAnimator(null);
        b.setElevation(0f);

        int content = on ? col(R.color.on_primary_container) : col(R.color.on_surface);
        GradientDrawable fill = new GradientDrawable();
        fill.setCornerRadius(dp(12));
        fill.setColor(on ? col(R.color.primary_container) : col(R.color.surface_variant));
        fill.setStroke(dp(1), on ? col(R.color.primary) : col(R.color.outline_variant));
        b.setTextColor(content);
        b.setCompoundDrawableTintList(ColorStateList.valueOf(content));
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(12));
        mask.setColor(Color.WHITE);
        b.setBackground(new RippleDrawable(
                ColorStateList.valueOf(col(R.color.ripple)), fill, mask));
        return b;
    }

    /** Up to three tools share one row; four (video) use two rows. */
    private View toolGrid(List<Button> tools) {
        int perRow = tools.size() <= 3 ? Math.max(1, tools.size()) : 2;
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        for (int start = 0; start < tools.size(); start += perRow) {
            int count = Math.min(perRow, tools.size() - start);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (start > 0) rowLp.topMargin = dp(8);
            row.setLayoutParams(rowLp);

            if (count == 1 && perRow > 1) row.addView(toolSpacer());
            for (int i = start; i < start + count; i++) {
                Button b = tools.get(i);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(72), 1f);
                lp.leftMargin = dp(4);
                lp.rightMargin = dp(4);
                b.setLayoutParams(lp);
                row.addView(b);
            }
            if (count == 1 && perRow > 1) row.addView(toolSpacer());
            grid.addView(row);
        }
        return grid;
    }

    private View toolSpacer() {
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 0.5f));
        return spacer;
    }

    /** Button style system: selected = filled primary, unselected = outlined.
     *  Min 48dp height, 12dp corners, consistent padding. */
    private void styleChip(Button b, boolean selected) {
        // Flat style: framework buttons carry an elevation animator that
        // draws a hard shadow behind the custom rounded background.
        b.setStateListAnimator(null);
        b.setElevation(0f);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(12));
        if (selected) {
            g.setColor(col(R.color.primary));
            b.setTextColor(col(R.color.on_primary));
        } else {
            g.setColor(col(R.color.surface));
            g.setStroke(dp(1), col(R.color.outline));
            b.setTextColor(col(R.color.on_surface));
        }
        b.setBackground(g);
        b.setTextSize(14);
        b.setMinHeight(dp(48));
        b.setAlpha(b.isEnabled() ? 1f : 0.45f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        b.setLayoutParams(lp);
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
    }

    /** Tonal button: primary-tint fill with dark-green text (picker footer). */
    private void styleTonalButton(Button b) {
        b.setStateListAnimator(null);
        b.setElevation(0f);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(12));
        g.setColor(col(R.color.primary_container));
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(12));
        mask.setColor(Color.WHITE);
        b.setBackground(new RippleDrawable(
                ColorStateList.valueOf(col(R.color.ripple)), g, mask));
        b.setTextColor(col(R.color.on_primary_container));
        b.setTextSize(14);
        b.setMinHeight(dp(48));
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
    }

    private View colorGrid(int current, IntConsumer onPick) {
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        int perRow = 5;
        for (int i = 0; i < PALETTE.length; i += perRow) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            if (i > 0) {
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rowLp.topMargin = dp(8);
                row.setLayoutParams(rowLp);
            }
            int last = Math.min(PALETTE.length, i + perRow);
            for (int j = i; j < last; j++) {
                final int color = PALETTE[j];
                Button sw = new Button(this);
                sw.setText("");
                sw.setContentDescription(String.format(java.util.Locale.US, "Color #%06X", 0xFFFFFF & color));
                sw.setBackground(swatchDrawable(color, color == current));
                sw.setMinWidth(0);
                sw.setMinHeight(0);
                sw.setPadding(0, 0, 0, 0);
                sw.setStateListAnimator(null);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
                if (j < last - 1) lp.rightMargin = dp(8);
                sw.setLayoutParams(lp);
                sw.setOnClickListener(v -> onPick.accept(color));
                row.addView(sw);
            }
            grid.addView(row);
        }
        return grid;
    }

    /** Round swatch with a green selection ring, safe on black and white. */
    private android.graphics.drawable.Drawable swatchDrawable(int color, boolean selected) {
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(selected ? col(R.color.primary) : col(R.color.outline));
        GradientDrawable fill = new GradientDrawable();
        fill.setShape(GradientDrawable.OVAL);
        fill.setColor(color);
        int inset = dp(selected ? 4 : 1);
        LayerDrawable swatch = new LayerDrawable(new GradientDrawable[]{ring, fill});
        swatch.setLayerInset(1, inset, inset, inset, inset);
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(Color.WHITE);
        return new RippleDrawable(ColorStateList.valueOf(col(R.color.ripple)), swatch, mask);
    }

    private View emojiGrid(String current, java.util.function.Consumer<String> onPick) {
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        int perRow = 5;
        List<String> emojis = Stickers.PICKER;
        for (int i = 0; i < emojis.size(); i += perRow) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            if (i > 0) {
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rowLp.topMargin = dp(6);
                row.setLayoutParams(rowLp);
            }
            int last = Math.min(emojis.size(), i + perRow);
            for (int j = i; j < last; j++) {
                final String emoji = emojis.get(j);
                Button b = new Button(this);
                b.setText(emoji);
                b.setTextSize(22);
                b.setAllCaps(false);
                b.setMinWidth(0);
                b.setMinHeight(0);
                b.setPadding(0, 0, 0, 0);
                b.setStateListAnimator(null);
                GradientDrawable cell = new GradientDrawable();
                cell.setCornerRadius(dp(12));
                cell.setColor(emoji.equals(current)
                        ? col(R.color.primary_container) : Color.TRANSPARENT);
                GradientDrawable mask = new GradientDrawable();
                mask.setCornerRadius(dp(12));
                mask.setColor(Color.WHITE);
                b.setBackground(new RippleDrawable(
                        ColorStateList.valueOf(col(R.color.ripple)), cell, mask));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
                if (j < last - 1) lp.rightMargin = dp(8);
                b.setLayoutParams(lp);
                b.setOnClickListener(v -> onPick.accept(emoji));
                row.addView(b);
            }
            grid.addView(row);
        }
        return grid;
    }

    // ---------------- dialogs ----------------

    private void confirmDeleteTrack(Models.Track track) {
        String msg;
        if (track.kind == Models.Kind.MANUAL) {
            msg = "Are you sure you want to delete this manual box?";
        } else if (isVideo && track.keyframes.size() > 1) {
            msg = "Are you sure you want to delete this face tracking box?\n\n"
                    + "If you delete it, you will need to rescan the video to track this face automatically again. "
                    + "If you just want to remove the effect, it's better to use the 'Show/Hide' option instead.";
        } else if (track.scopeIndex >= 0) {
            msg = "Are you sure you want to delete this detected face?";
        } else {
            msg = "Are you sure you want to delete this detected face?\n\n"
                    + "If you delete it, you will need to rescan the video to track this face automatically again. "
                    + "If you just want to remove the effect, it's better to use the 'Show/Hide' option instead.";
        }
        new AlertDialog.Builder(this)
                .setTitle("Delete box?")
                .setMessage(msg)
                .setPositiveButton("Delete", (d, w) -> {
                    pushUndo();
                    p.tracks.remove(track);
                    p.suppressedTrackIds.add(track.id);
                    if (selectedTrackId == track.id) selectedTrackId = -1;
                    saveProject();
                    renderPreviewAsync();
                    buildPanel();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showBoxOverrideDialog(Models.Track track) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(8), dp(16), dp(8));

        TextView title = new TextView(this);
        title.setText("This box only (" + kindLabel(track.kind) + ")");
        title.setTextSize(16);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        content.addView(title);

        TextView colorHint = new TextView(this);
        colorHint.setText("Double-tap a colored box to give just that one its own color.");
        colorHint.setTextSize(13);
        content.addView(colorHint);
        Integer curColor = p.trackColors.get(track.id);
        content.addView(colorGrid(curColor != null ? curColor : p.solidColor, color -> {
            pushUndo();
            p.trackColors.put(track.id, color);
            saveProject();
            renderPreviewAsync();
        }));

        TextView emojiHint = new TextView(this);
        emojiHint.setText("Double-tap an emoji box to give just that one its own emoji.");
        emojiHint.setTextSize(13);
        emojiHint.setPadding(0, dp(10), 0, 0);
        content.addView(emojiHint);
        String curEmoji = p.trackEmojis.get(track.id);
        content.addView(emojiGrid(curEmoji != null ? curEmoji : p.emoji, emoji -> {
            pushUndo();
            p.trackEmojis.put(track.id, emoji);
            saveProject();
            renderPreviewAsync();
        }));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(content)
                .setPositiveButton("Done", null)
                .setNegativeButton("Reset this box", (d, w) -> {
                    pushUndo();
                    p.trackColors.remove(track.id);
                    p.trackEmojis.remove(track.id);
                    saveProject();
                    renderPreviewAsync();
                })
                .create();
        dialog.show();
    }

    private boolean pendingScanAllPhotos = false;

    private void showScanDialog() {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        final int dialogW = Math.min(screenW - dp(32), dp(460));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_dialog);
        card.setPadding(dp(20), dp(18), dp(20), dp(16));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(iconBadge(R.drawable.ic_scan_face, 44));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleColLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleColLp.leftMargin = dp(12);
        titleCol.setLayoutParams(titleColLp);

        TextView title = new TextView(this);
        title.setText("Scan options");
        title.setTextSize(19);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setTextColor(col(R.color.on_surface));
        titleCol.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Choose what to look for, then scan.");
        subtitle.setTextSize(13);
        subtitle.setTextColor(col(R.color.on_surface_variant));
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(1);
        subtitle.setLayoutParams(subLp);
        titleCol.addView(subtitle);
        header.addView(titleCol);
        content.addView(header);

        content.addView(dialogSectionLabel("Detect"));
        LinearLayout detectCard = newCard();
        detectCard.setPadding(dp(16), dp(2), dp(16), dp(2));

        final Switch swFaces = scanSwitch();
        swFaces.setChecked(p.scanFaces);
        detectCard.addView(scanOptionRow("Faces",
                "Blur every face found in this photo.", swFaces));
        detectCard.addView(thinDivider());

        final Switch swPlates = scanSwitch();
        swPlates.setChecked(p.scanPlates);
        detectCard.addView(scanOptionRow("License plates",
                "Reads plate-shaped text and hides it.", swPlates));
        detectCard.addView(thinDivider());

        final Switch swPersons = scanSwitch();
        swPersons.setChecked(p.scanPersons && !isVideo);
        swPersons.setEnabled(!isVideo);
        LinearLayout personsRow = scanOptionRow("Whole people",
                isVideo ? "Photos only — not available for video."
                        : "Blur full bodies, even from behind.", swPersons);
        if (isVideo) personsRow.setAlpha(0.45f);
        detectCard.addView(personsRow);
        detectCard.addView(thinDivider());

        final Switch swFallback = scanSwitch();
        swFallback.setChecked(p.scanPersonFallback && !isVideo);
        LinearLayout fallbackRow = scanOptionRow("People facing away",
                "Adds people whose faces aren't visible.", swFallback);
        detectCard.addView(fallbackRow);
        content.addView(detectCard);

        content.addView(dialogSectionLabel("Speed"));
        LinearLayout speedCard = newCard();
        final int[] speed = {p.scanFast ? 0 : 1};
        LinearLayout segments = new LinearLayout(this);
        segments.setOrientation(LinearLayout.HORIZONTAL);
        segments.setBackgroundResource(R.drawable.bg_segment_container);
        segments.setPadding(dp(4), dp(4), dp(4), dp(4));
        final Button btnFast = scanSegment("Fast");
        final Button btnPrecise = scanSegment("Precise");
        segments.addView(btnFast);
        segments.addView(btnPrecise);

        final TextView speedHelp = new TextView(this);
        speedHelp.setTextSize(12);
        speedHelp.setLineSpacing(0, 1.15f);
        speedHelp.setTextColor(col(R.color.on_surface_variant));
        LinearLayout.LayoutParams helpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        helpLp.topMargin = dp(10);
        speedHelp.setLayoutParams(helpLp);
        speedCard.addView(segments);
        speedCard.addView(speedHelp);

        Runnable applySpeed = () -> {
            boolean fast = speed[0] == 0;
            btnFast.setBackgroundResource(fast
                    ? R.drawable.bg_segment_selected : R.drawable.bg_segment_unselected);
            btnFast.setTextColor(fast ? col(R.color.on_primary) : col(R.color.on_surface_variant));
            btnPrecise.setBackgroundResource(fast
                    ? R.drawable.bg_segment_unselected : R.drawable.bg_segment_selected);
            btnPrecise.setTextColor(fast
                    ? col(R.color.on_surface_variant) : col(R.color.on_primary));
            speedHelp.setText(fast
                    ? "Quick pass for selfies, portraits, and small groups."
                    : "Slower, finds smaller and partial faces, and double-checks look-alikes.");
        };
        applySpeed.run();
        btnFast.setOnClickListener(v -> { speed[0] = 0; applySpeed.run(); });
        btnPrecise.setOnClickListener(v -> { speed[0] = 1; applySpeed.run(); });
        content.addView(speedCard);

        final Switch swBatch;
        if (p.isBatch() && !isVideo) {
            content.addView(dialogSectionLabel("Photos"));
            LinearLayout batchCard = newCard();
            batchCard.setPadding(dp(16), dp(2), dp(16), dp(2));
            swBatch = scanSwitch();
            swBatch.setChecked(false);
            batchCard.addView(scanOptionRow("All " + p.media.size() + " photos",
                    "Run this same scan on every photo.", swBatch));
            content.addView(batchCard);
        } else {
            swBatch = null;
        }

        MaxHeightScrollView page = new MaxHeightScrollView();
        page.setMaxHeight(screenH - dp(140));
        page.setFillViewport(false);
        page.setVerticalScrollBarEnabled(false);
        page.addView(content);
        page.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(page);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams buttonsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonsLp.topMargin = dp(16);
        buttons.setLayoutParams(buttonsLp);

        Button btnCancel = new Button(this);
        btnCancel.setText("Cancel");
        btnCancel.setAllCaps(false);
        styleChip(btnCancel, false);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        cancelLp.rightMargin = dp(8);
        btnCancel.setLayoutParams(cancelLp);
        buttons.addView(btnCancel);

        Button btnScan = new Button(this);
        btnScan.setText("Scan");
        btnScan.setAllCaps(false);
        styleChip(btnScan, true);
        btnScan.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));
        buttons.addView(btnScan);
        card.addView(buttons);

        final Runnable refresh = () -> {
            boolean fallbackAvailable = !isVideo && swFaces.isChecked() && !swPersons.isChecked();
            swFallback.setEnabled(fallbackAvailable);
            fallbackRow.setAlpha(fallbackAvailable ? 1f : 0.45f);
            boolean any = swFaces.isChecked() || swPlates.isChecked()
                    || (swPersons.isChecked() && !isVideo);
            btnScan.setEnabled(any);
            btnScan.setAlpha(any ? 1f : 0.45f);
        };
        swFaces.setOnCheckedChangeListener((b, checked) -> refresh.run());
        swPlates.setOnCheckedChangeListener((b, checked) -> refresh.run());
        swPersons.setOnCheckedChangeListener((b, checked) -> refresh.run());
        refresh.run();

        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(card);
        dialog.setCancelable(true);
        btnCancel.setOnClickListener(v -> dialog.dismiss());
        btnScan.setOnClickListener(v -> {
            boolean any = swFaces.isChecked() || swPlates.isChecked()
                    || (swPersons.isChecked() && !isVideo);
            if (!any) {
                dialog.dismiss();
                Toast.makeText(this, "Nothing was found. You can still add areas to blur manually.",
                        Toast.LENGTH_LONG).show();
                return;
            }
            p.scanFaces = swFaces.isChecked();
            p.scanPlates = swPlates.isChecked();
            p.scanPersons = swPersons.isChecked() && !isVideo;
            p.scanPersonFallback = swFallback.isChecked() && p.scanFaces
                    && !isVideo && !p.scanPersons;
            p.scanFast = speed[0] == 0;
            pendingScanAllPhotos = swBatch != null && swBatch.isChecked();
            dialog.dismiss();
            runScan();
        });
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.CENTER);
            window.setLayout(dialogW, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setDimAmount(0.48f);
        }
    }

    private TextView dialogSectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text.toUpperCase(java.util.Locale.US));
        tv.setTextSize(11);
        tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
        tv.setLetterSpacing(0.12f);
        tv.setTextColor(col(R.color.on_surface_variant));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(18);
        lp.bottomMargin = dp(8);
        tv.setLayoutParams(lp);
        return tv;
    }

    private Switch scanSwitch() {
        Switch sw = new Switch(this);
        sw.setShowText(false);
        sw.setMinHeight(dp(48));
        sw.setMinWidth(dp(48));
        return sw;
    }

    private LinearLayout scanOptionRow(String titleText, String helper, Switch sw) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(0, dp(6), 0, dp(6));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextSize(14);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setTextColor(col(R.color.on_surface));
        col.addView(title);

        if (helper != null && !helper.isEmpty()) {
            TextView sub = new TextView(this);
            sub.setText(helper);
            sub.setTextSize(12);
            sub.setTextColor(col(R.color.on_surface_variant));
            sub.setLineSpacing(0, 1.15f);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = dp(1);
            sub.setLayoutParams(subLp);
            col.addView(sub);
        }
        row.addView(col);

        sw.setContentDescription(titleText);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.leftMargin = dp(12);
        sw.setLayoutParams(swLp);
        row.addView(sw);
        row.setOnClickListener(v -> {
            if (sw.isEnabled()) sw.setChecked(!sw.isChecked());
        });
        return row;
    }

    private View thinDivider() {
        View divider = new View(this);
        divider.setBackgroundColor(col(R.color.outline_variant));
        divider.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return divider;
    }

    private ImageView iconBadge(int iconRes, int sizeDp) {
        ImageView icon = new ImageView(this);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(col(R.color.primary_container));
        icon.setBackground(circle);
        icon.setImageResource(iconRes);
        icon.setColorFilter(col(R.color.primary));
        int pad = dp(Math.max(8, sizeDp / 4));
        icon.setPadding(pad, pad, pad, pad);
        icon.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return icon;
    }

    private Button scanSegment(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setStateListAnimator(null);
        b.setElevation(0f);
        b.setMinWidth(0);
        b.setMinHeight(0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        lp.leftMargin = dp(2);
        lp.rightMargin = dp(2);
        b.setLayoutParams(lp);
        return b;
    }

    /** Live handle to the custom scan/progress card. */
    private final class ScanStatus {
        Dialog dialog;
        TextView statusView;
        TextView percentView;
        ProgressBar bar;
        Button cancelButton;
        ObjectAnimator pulse;
        ValueAnimator pctAnim;
        boolean determinate;
        int shown;
        boolean cancelRequested;

        void update(int pct, String label) {
            if (dialog == null || !dialog.isShowing()) return;
            statusView.setText(scanStatusText(label));
            if (!determinate) return;
            int target = Math.max(0, Math.min(100, pct));
            if (target <= shown) return;
            if (pctAnim != null) pctAnim.cancel();
            pctAnim = ValueAnimator.ofInt(shown, target);
            pctAnim.setDuration(280);
            pctAnim.setInterpolator(new DecelerateInterpolator());
            pctAnim.addUpdateListener(a -> {
                int value = (int) a.getAnimatedValue();
                shown = value;
                bar.setProgress(value);
                percentView.setText(value + "%");
            });
            pctAnim.start();
        }

        void dismiss() {
            if (pulse != null) pulse.cancel();
            if (pctAnim != null) pctAnim.cancel();
            if (dialog != null && dialog.isShowing()) dialog.dismiss();
        }
    }

    private ScanStatus showScanStatus(String titleText, String initialStatus,
                                      boolean determinate, Runnable onCancel) {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int dialogW = Math.min(screenW - dp(48), dp(360));

        ScanStatus ui = new ScanStatus();
        ui.determinate = determinate;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackgroundResource(R.drawable.bg_dialog);
        card.setPadding(dp(22), dp(22), dp(22), dp(18));

        ImageView icon = iconBadge(R.drawable.ic_scan_face, 56);
        card.addView(icon);

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextSize(19);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setTextColor(col(R.color.on_surface));
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = dp(14);
        title.setLayoutParams(titleLp);
        card.addView(title);

        ui.statusView = new TextView(this);
        ui.statusView.setText(scanStatusText(initialStatus));
        ui.statusView.setTextSize(13);
        ui.statusView.setTextColor(col(R.color.on_surface_variant));
        ui.statusView.setGravity(Gravity.CENTER);
        ui.statusView.setLineSpacing(0, 1.15f);
        ui.statusView.setMaxLines(3);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = dp(4);
        ui.statusView.setLayoutParams(statusLp);
        card.addView(ui.statusView);

        if (determinate) {
            ui.bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            ui.bar.setMax(100);
            ui.bar.setProgress(0);
            ui.bar.setProgressDrawable(getDrawable(R.drawable.progress_primary));
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
            barLp.topMargin = dp(16);
            ui.bar.setLayoutParams(barLp);
            card.addView(ui.bar);

            ui.percentView = new TextView(this);
            ui.percentView.setText("0%");
            ui.percentView.setTextSize(12);
            ui.percentView.setTypeface(ui.percentView.getTypeface(),
                    android.graphics.Typeface.BOLD);
            ui.percentView.setTextColor(col(R.color.primary));
            ui.percentView.setGravity(Gravity.END);
            LinearLayout.LayoutParams pctLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pctLp.topMargin = dp(6);
            ui.percentView.setLayoutParams(pctLp);
            card.addView(ui.percentView);
        } else {
            ProgressBar spinner = new ProgressBar(this);
            spinner.setIndeterminate(true);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(col(R.color.primary)));
            LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(dp(30), dp(30));
            spinLp.topMargin = dp(16);
            spinner.setLayoutParams(spinLp);
            card.addView(spinner);
        }

        LinearLayout privacy = new LinearLayout(this);
        privacy.setOrientation(LinearLayout.HORIZONTAL);
        privacy.setGravity(Gravity.CENTER);
        ImageView shield = new ImageView(this);
        shield.setImageResource(R.drawable.ic_shield);
        shield.setColorFilter(col(R.color.primary));
        shield.setLayoutParams(new LinearLayout.LayoutParams(dp(15), dp(15)));
        privacy.addView(shield);
        TextView privacyText = new TextView(this);
        privacyText.setText("Runs on your device. Nothing is uploaded.");
        privacyText.setTextSize(12);
        privacyText.setTextColor(col(R.color.on_surface_variant));
        LinearLayout.LayoutParams privacyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        privacyLp.leftMargin = dp(6);
        privacyText.setLayoutParams(privacyLp);
        privacy.addView(privacyText);
        LinearLayout.LayoutParams privacyRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        privacyRowLp.topMargin = dp(14);
        privacy.setLayoutParams(privacyRowLp);
        card.addView(privacy);

        ui.cancelButton = new Button(this);
        ui.cancelButton.setText("Cancel");
        ui.cancelButton.setAllCaps(false);
        styleChip(ui.cancelButton, false);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        cancelLp.topMargin = dp(16);
        ui.cancelButton.setLayoutParams(cancelLp);
        if (onCancel != null) {
            ui.cancelButton.setOnClickListener(v -> {
                if (ui.cancelRequested) return;
                ui.cancelRequested = true;
                ui.cancelButton.setEnabled(false);
                ui.cancelButton.setText("Cancelling…");
                onCancel.run();
            });
        } else {
            ui.cancelButton.setVisibility(View.GONE);
        }
        card.addView(ui.cancelButton);

        MaxHeightScrollView page = new MaxHeightScrollView();
        page.setMaxHeight(screenH - dp(140));
        page.setFillViewport(false);
        page.setVerticalScrollBarEnabled(false);
        page.addView(card);

        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(page);
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);
        ui.dialog = dialog;
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.CENTER);
            window.setLayout(dialogW, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setDimAmount(0.52f);
        }

        ui.pulse = ObjectAnimator.ofFloat(icon, "alpha", 1f, 0.55f);
        ui.pulse.setDuration(950);
        ui.pulse.setRepeatMode(ValueAnimator.REVERSE);
        ui.pulse.setRepeatCount(ValueAnimator.INFINITE);
        ui.pulse.start();
        dialog.setOnDismissListener(d -> {
            if (ui.pulse != null) ui.pulse.cancel();
        });
        return ui;
    }

    private static String scanStatusText(String raw) {
        if (raw == null || raw.isEmpty()) return "Preparing…";
        switch (raw) {
            case "Faces": return "Looking for faces…";
            case "Double-checking faces": return "Double-checking faces…";
            case "License plates": return "Reading license plates…";
            case "People": return "Finding people…";
            case "People without visible faces": return "Checking people from behind…";
            case "Done": return "Finishing up…";
            default:
                if (raw.startsWith("Scanning video…")) {
                    return "Scanning video frames…" + raw.substring("Scanning video…".length());
                }
                return raw;
        }
    }

    /** ScrollView that caps itself instead of forcing a huge dialog. */
    private final class MaxHeightScrollView extends ScrollView {
        private int maxHeight;

        MaxHeightScrollView() {
            super(EditorActivity.this);
        }

        void setMaxHeight(int px) {
            maxHeight = px;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (maxHeight > 0) {
                heightMeasureSpec = MeasureSpec.makeMeasureSpec(
                        maxHeight, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    /** Save person masks and replace the auto tracks of one photo scope. */
    private void applyPhotoScanResult(ScanService.Result r, int scope) {
        for (Map.Entry<Integer, Bitmap> e : r.masks.entrySet()) {
            Models.Track t = null;
            for (Models.Track candidate : r.tracks) {
                if (candidate.id == e.getKey()) { t = candidate; break; }
            }
            if (t != null) {
                try { saveMaskPng(t, e.getValue()); }
                catch (Exception ex) { e.getValue().recycle(); }
            } else {
                e.getValue().recycle();
            }
        }
        Iterator<Models.Track> it = p.tracks.iterator();
        while (it.hasNext()) {
            Models.Track t = it.next();
            if (t.kind != Models.Kind.MANUAL && t.scopeIndex == scope) it.remove();
        }
        p.tracks.addAll(r.tracks);
    }

    private void runScan() {
        final boolean batchAll = pendingScanAllPhotos && p.isBatch() && !isVideo;
        pendingScanAllPhotos = false;
        pushUndo();
        AtomicBoolean cancel = new AtomicBoolean(false);
        ScanStatus status = showScanStatus(
                isVideo ? "Scanning video" : (batchAll ? "Scanning photos" : "Scanning photo"),
                "Preparing the image…", true, () -> cancel.set(true));
        ScanService service = new ScanService(this);
        bg.execute(() -> {
            try {
                ScanService.Result result;
                if (isVideo) {
                    result = service.scanVideo(currentMediaFile(), p,
                            p.scanFaces, p.scanPlates, p.scanFast, cancel,
                            (pct, label) -> main.post(() -> status.update(pct, label)));
                    // Replace auto tracks, keep manual ones.
                    Iterator<Models.Track> it = p.tracks.iterator();
                    while (it.hasNext()) {
                        if (it.next().kind != Models.Kind.MANUAL) it.remove();
                    }
                    p.tracks.addAll(result.tracks);
                } else if (batchAll) {
                    // Detect in every photo of the batch in one go (quick
                    // finish): scan each photo, then auto-select everything
                    // found; the picker still opens for fine-tuning.
                    ScanService.Result aggregate = new ScanService.Result();
                    int totalPhotos = p.media.size();
                    for (int i = 0; i < totalPhotos; i++) {
                        if (cancel.get()) throw new ScanService.Cancelled();
                        Models.MediaEntry entry = p.media.get(i);
                        File photoFile = store.mediaFile(p, entry);
                        Bitmap bmp = MediaUtil.decodePhoto(photoFile, 3072);
                        if (bmp == null) continue;
                        final int photoIdx = i;
                        ScanService.Result r = service.scanPhoto(bmp, p, i,
                                p.scanFaces, p.scanPlates, p.scanPersons, p.scanPersonFallback, p.scanFast, cancel,
                                (pct, label) -> main.post(() -> status.update(
                                        photoIdx * 100 / totalPhotos + pct / totalPhotos,
                                        "Photo " + (photoIdx + 1)
                                                + " of " + totalPhotos + " — " + label)));
                        bmp.recycle();
                        applyPhotoScanResult(r, i);
                        aggregate.tracks.addAll(r.tracks);
                    }
                    for (Models.Track t : p.tracks) {
                        if (t.kind != Models.Kind.MANUAL) {
                            t.selected = true;
                            t.hidden = false;
                        }
                    }
                    result = aggregate;
                } else {
                    // Own decode for the scan: baseBitmap may be recycled by a
                    // scope switch while the scan thread is reading it.
                    Bitmap bmp = MediaUtil.decodePhoto(currentMediaFile(), 3072);
                    result = service.scanPhoto(bmp, p, scopeIndex,
                            p.scanFaces, p.scanPlates, p.scanPersons, p.scanPersonFallback, p.scanFast, cancel,
                            (pct, label) -> main.post(() -> status.update(pct, label)));
                    if (bmp != null) bmp.recycle();
                    applyPhotoScanResult(result, scopeIndex);
                }
                main.post(() -> {
                    status.dismiss();
                    selectedTrackId = -1;
                    saveProject();
                    renderPreviewAsync();
                    buildPanel();
                    if (!result.foundSomething()) {
                        Toast.makeText(this, "Nothing was found. You can still add areas to blur manually.",
                                Toast.LENGTH_LONG).show();
                    } else {
                        if (batchAll) {
                            Toast.makeText(this, "Detected in all " + p.media.size()
                                            + " photos — all faces selected.",
                                    Toast.LENGTH_LONG).show();
                        }
                        // Pick exactly which detected faces to blur from the
                        // thumbnail grid — no need to hunt boxes on the image.
                        // Batch scans show faces from every scanned photo.
                        showFacePicker(batchAll);
                    }
                });
            } catch (ScanService.Cancelled e) {
                main.post(() -> {
                    status.dismiss();
                    Toast.makeText(this, "Scan cancelled.", Toast.LENGTH_SHORT).show();
                });
            } catch (Throwable e) {
                // Throwable (not just Exception): an OutOfMemoryError during
                // a scan must surface as an error message, not kill the app.
                android.util.Log.e("BlurLiteScan", "Scan failed", e);
                main.post(() -> {
                    status.dismiss();
                    String detail = e.getMessage() != null && !e.getMessage().isEmpty()
                            ? ": " + e.getMessage() : "";
                    Toast.makeText(this, "Something went wrong while scanning" + detail
                                    + ". Please try again.",
                            Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    // ---------------- detected-faces picker popup ----------------

    private List<Models.Track> pickerTracks(boolean allPhotos) {
        List<Models.Track> out = new ArrayList<>();
        boolean everyPhoto = allPhotos && p.isBatch() && !isVideo;
        for (Models.Track t : p.tracks) {
            if (t.kind == Models.Kind.MANUAL) continue;
            if (everyPhoto ? t.scopeIndex < 0 : t.scopeIndex != regionScope()) continue;
            if (t.keyframes.isEmpty()) continue;
            out.add(t);
        }
        out.sort((x, y) -> {
            if (everyPhoto) {
                int s = Integer.compare(x.scopeIndex, y.scopeIndex);
                if (s != 0) return s;
            }
            int c = x.kind.compareTo(y.kind);
            if (c != 0) return c;
            NfRect rx = x.rectAt(x.keyframes.get(0).tMs);
            NfRect ry = y.rectAt(y.keyframes.get(0).tMs);
            if (rx == null || ry == null) return 0;
            return Float.compare(rx.cx(), ry.cx());
        });
        return out;
    }

    private void showFacePicker() {
        showFacePicker(false);
    }

    /**
     * @param allPhotos include detected tracks from every photo of a batch,
     *        grouped and labelled by photo, instead of just the current one.
     */
    private void showFacePicker(boolean allPhotos) {
        final boolean photoLabels = allPhotos && p.isBatch() && !isVideo;
        final List<Models.Track> tracks = pickerTracks(allPhotos);
        if (tracks.isEmpty()) {
            Toast.makeText(this, "Nothing was found. You can still add areas to blur manually.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        final Map<Integer, Boolean> previous = new HashMap<>();
        for (Models.Track t : tracks) previous.put(t.id, t.selected);
        final Bitmap capturedBase = baseBitmap;
        ScanStatus loading = showScanStatus("Preparing faces",
                "Cropping detected faces…", false, null);
        bg.execute(() -> {
            List<Bitmap> squares = new ArrayList<>(tracks.size());
            Map<Long, Bitmap> localFrames = new HashMap<>();
            // Tracks are sorted by scope, so each photo is decoded once, its
            // crops made, then the temporary source is released before the
            // next photo. The current photo reuses the already-loaded base.
            int n = tracks.size();
            for (int i = 0; i < n; ) {
                int scope = tracks.get(i).scopeIndex;
                Bitmap src = null;
                boolean ownSource = false;
                if (!isVideo) {
                    if (scope == scopeIndex) {
                        src = capturedBase;
                    } else if (scope >= 0 && scope < p.media.size()) {
                        src = MediaUtil.decodePhoto(
                                store.mediaFile(p, p.media.get(scope)), 1024);
                        ownSource = src != null;
                    }
                }
                int j = i;
                while (j < n && tracks.get(j).scopeIndex == scope) {
                    squares.add(makeSquareCrop(tracks.get(j), src, localFrames));
                    j++;
                }
                if (ownSource && src != null && !src.isRecycled()) src.recycle();
                i = j;
            }
            main.post(() -> {
                loading.dismiss();
                showFacePickerDialog(tracks, squares, previous, photoLabels);
            });
        });
    }

    private Bitmap makeSquareCrop(Models.Track track, Bitmap capturedBase,
                                  Map<Long, Bitmap> localFrames) {
        long t0 = track.keyframes.get(0).tMs;
        Bitmap src;
        if (isVideo) {
            long bucket = (t0 / 500L) * 500L;
            src = localFrames.get(bucket);
            if (src == null) {
                src = frameAt(t0, 720);
                if (src != null) localFrames.put(bucket, src);
            }
        } else {
            src = capturedBase;
        }
        if (src == null) return placeholderSquare();
        NfRect r = track.rectAt(t0);
        if (r == null) return placeholderSquare();
        Float s = p.trackScales.get(track.id);
        if (s != null) r = r.scaled(s);
        if (track.kind == Models.Kind.FACE && p.faceScale > 0 && p.faceScale != 1f) {
            r = r.scaled(p.faceScale);
        }
        r = r.expanded(0.18f);
        int sw = src.getWidth(), sh = src.getHeight();
        float cx = r.cx() * sw, cy = r.cy() * sh;
        float side = Math.max(r.w() * sw, r.h() * sh) * 1.18f;
        side = Math.max(side, 8f);
        int iw = (int) Math.min(side, sw);
        int ih = (int) Math.min(side, sh);
        int x = (int) Math.round(cx - iw / 2f);
        int y = (int) Math.round(cy - ih / 2f);
        x = Math.max(0, Math.min(x, sw - iw));
        y = Math.max(0, Math.min(y, sh - ih));
        Bitmap crop = Bitmap.createBitmap(src, x, y, Math.max(1, iw), Math.max(1, ih));
        Bitmap scaled = Bitmap.createScaledBitmap(crop, 176, 176, true);
        if (scaled == crop) {
            // A 176px source returns itself; copy so the thumb survives the
            // temporary photo bitmap being recycled after this call.
            Bitmap copy = crop.copy(Bitmap.Config.ARGB_8888, false);
            if (copy != null) scaled = copy;
        }
        return scaled != null ? scaled : placeholderSquare();
        // Subset crops are intentionally not recycled (shared storage).
    }

    private Bitmap placeholderSquare() {
        Bitmap bmp = Effects.ensureMutable(
                Bitmap.createBitmap(176, 176, Bitmap.Config.ARGB_8888));
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.parseColor("#CBD5E1"));
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTextSize(64f);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText("?", 88f, 108f, p);
        return bmp;
    }

    private Bitmap drawCircleThumb(Bitmap square, boolean selected) {
        int S = 176;
        Bitmap out = Effects.ensureMutable(
                Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888));
        Canvas c = new Canvas(out);
        c.save();
        Path circle = new Path();
        circle.addCircle(S / 2f, S / 2f, S / 2f - 2f, Path.Direction.CW);
        c.clipPath(circle);
        c.drawBitmap(square, null, new android.graphics.Rect(0, 0, S, S), null);
        if (!selected) c.drawColor(Color.argb(70, 15, 23, 42));
        c.restore();
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(7f);
        ring.setColor(selected ? Color.parseColor("#EF4444") : col(R.color.outline));
        c.drawCircle(S / 2f, S / 2f, S / 2f - 5f, ring);
        if (selected) {
            Paint badge = new Paint(Paint.ANTI_ALIAS_FLAG);
            badge.setColor(Color.parseColor("#EF4444"));
            c.drawCircle(S - 30f, S - 30f, 17f, badge);
            Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
            text.setColor(Color.WHITE);
            text.setTextSize(26f);
            text.setFakeBoldText(true);
            text.setTextAlign(Paint.Align.CENTER);
            c.drawText("✓", S - 30f, S - 21f, text);
        }
        return out;
    }

    private void showFacePickerDialog(List<Models.Track> tracks, List<Bitmap> squares,
                                      Map<Integer, Boolean> previous, boolean photoLabels) {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        // Centered card, side-inset on phones and capped on tablets.
        final int dialogW = Math.min(screenW - dp(32), dp(430));
        int contentW = dialogW - dp(40);
        int cellW = contentW / 3;
        final int thumbSize = Math.max(dp(56), Math.min(dp(92), cellW - dp(8)));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(16));
        root.setBackgroundResource(R.drawable.bg_dialog);

        TextView header = new TextView(this);
        header.setTextSize(18);
        header.setTypeface(header.getTypeface(), android.graphics.Typeface.BOLD);
        header.setTextColor(col(R.color.on_surface));
        root.addView(header);
        TextView sub = new TextView(this);
        sub.setText(photoLabels
                ? "Faces from every scanned photo. Tap to include or exclude."
                : "Tap faces to blur them. Press back to cancel.");
        sub.setTextSize(13);
        sub.setTextColor(col(R.color.on_surface_variant));
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(2);
        sub.setLayoutParams(subLp);
        root.addView(sub);

        ScrollView scroll = new ScrollView(this);
        int rowH = thumbSize + dp(30);
        int headerH = dp(30);
        int rowCount = 0, headerCount = 0;
        for (int start = 0; start < tracks.size(); ) {
            int scope = tracks.get(start).scopeIndex;
            int end = start;
            while (end < tracks.size() && tracks.get(end).scopeIndex == scope) end++;
            rowCount += (end - start + 2) / 3;
            if (photoLabels) headerCount++;
            start = end;
        }
        int gridH = Math.min(rowCount * rowH + headerCount * headerH
                        + Math.max(0, rowCount - 1) * dp(2),
                (int) (screenH * 0.50f));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, gridH);
        scrollLp.topMargin = dp(12);
        scroll.setLayoutParams(scrollLp);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(grid);
        root.addView(scroll);

        final List<ImageView> cells = new ArrayList<>();
        final List<Bitmap> thumbs = new ArrayList<>();

        // Equal-weight rows keep the three columns perfectly aligned. In the
        // batch picker, each photo gets its own labelled section and rows
        // never cross a photo boundary.
        for (int start = 0; start < tracks.size(); ) {
            int scope = tracks.get(start).scopeIndex;
            int groupEnd = start;
            while (groupEnd < tracks.size() && tracks.get(groupEnd).scopeIndex == scope) {
                groupEnd++;
            }
            if (photoLabels) grid.addView(pickerPhotoHeader(scope));
            for (int rowStart = start; rowStart < groupEnd; rowStart += 3) {
                int end = Math.min(rowStart + 3, groupEnd);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (rowStart > start) rowLp.topMargin = dp(2);
                row.setLayoutParams(rowLp);

                for (int i = rowStart; i < end; i++) {
                    final Models.Track track = tracks.get(i);
                    final int idx = i;

                    LinearLayout cell = new LinearLayout(this);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    cell.setGravity(Gravity.CENTER_HORIZONTAL);
                    cell.setPadding(dp(4), dp(4), dp(4), dp(4));
                    cell.setLayoutParams(new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    ImageView iv = new ImageView(this);
                    iv.setLayoutParams(new LinearLayout.LayoutParams(thumbSize, thumbSize));
                    iv.setContentDescription("Face " + (i + 1));
                    Bitmap thumb = drawCircleThumb(squares.get(i), track.selected);
                    thumbs.add(thumb);
                    iv.setImageBitmap(thumb);
                    cells.add(iv);
                    cell.addView(iv);

                    TextView labelView = new TextView(this);
                    labelView.setText(photoLabels
                            ? "Photo " + (track.scopeIndex + 1)
                            : String.valueOf(i + 1));
                    labelView.setTextSize(12);
                    labelView.setTextColor(col(R.color.on_surface_variant));
                    labelView.setGravity(Gravity.CENTER);
                    LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    labelLp.topMargin = dp(2);
                    labelView.setLayoutParams(labelLp);
                    cell.addView(labelView);

                    cell.setOnClickListener(v -> {
                        track.selected = !track.selected;
                        Bitmap nt = drawCircleThumb(squares.get(idx), track.selected);
                        iv.setImageBitmap(nt);
                        Bitmap old = thumbs.set(idx, nt);
                        if (old != null && !old.isRecycled()) old.recycle();
                        updatePickerHeader(header, tracks, photoLabels);
                    });
                    row.addView(cell);
                }
                // Empty equal-weight cells keep a short last row aligned.
                for (int i = end; i < rowStart + 3; i++) {
                    View pad = new View(this);
                    pad.setLayoutParams(new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    pad.setMinimumHeight(1);
                    row.addView(pad);
                }
                grid.addView(row);
            }
            start = groupEnd;
        }
        updatePickerHeader(header, tracks, photoLabels);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams buttonsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonsLp.topMargin = dp(16);
        buttons.setLayoutParams(buttonsLp);
        Button btnAll = new Button(this);
        btnAll.setText("Select all");
        btnAll.setAllCaps(false);
        styleTonalButton(btnAll);
        LinearLayout.LayoutParams allLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        allLp.rightMargin = dp(8);
        btnAll.setLayoutParams(allLp);
        btnAll.setOnClickListener(v -> {
            for (Models.Track t : tracks) t.selected = true;
            refreshPickerThumbs(cells, thumbs, tracks, squares);
            updatePickerHeader(header, tracks, photoLabels);
        });
        buttons.addView(btnAll);
        Button btnNone = new Button(this);
        btnNone.setText("None");
        btnNone.setAllCaps(false);
        styleChip(btnNone, false);
        LinearLayout.LayoutParams noneLp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        noneLp.rightMargin = dp(8);
        btnNone.setLayoutParams(noneLp);
        btnNone.setOnClickListener(v -> {
            for (Models.Track t : tracks) t.selected = false;
            refreshPickerThumbs(cells, thumbs, tracks, squares);
            updatePickerHeader(header, tracks, photoLabels);
        });
        buttons.addView(btnNone);
        Button btnDone = new Button(this);
        btnDone.setText("Done");
        btnDone.setAllCaps(false);
        styleChip(btnDone, true);
        btnDone.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));
        buttons.addView(btnDone);
        root.addView(buttons);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(root)
                .setCancelable(true)
                .create();
        Runnable restore = () -> {
            for (Models.Track t : tracks) {
                Boolean was = previous.get(t.id);
                if (was != null) t.selected = was;
            }
        };
        dialog.setOnCancelListener(d -> restore.run());
        btnDone.setOnClickListener(v -> {
            dialog.dismiss();
            for (Bitmap b : thumbs) if (b != null && !b.isRecycled()) b.recycle();
            for (Bitmap b : squares) if (b != null && !b.isRecycled()) b.recycle();
            selectedTrackId = -1;
            saveProject();
            renderPreviewAsync();
            buildPanel();
            maybeShowFaceHint();
        });
        dialog.setOnDismissListener(d -> {
            for (Bitmap b : thumbs) if (b != null && !b.isRecycled()) b.recycle();
            for (Bitmap b : squares) if (b != null && !b.isRecycled()) b.recycle();
        });
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setGravity(Gravity.CENTER);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setLayout(dialogW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void refreshPickerThumbs(List<ImageView> cells, List<Bitmap> thumbs,
                                     List<Models.Track> tracks, List<Bitmap> squares) {
        for (int i = 0; i < tracks.size(); i++) {
            Bitmap nt = drawCircleThumb(squares.get(i), tracks.get(i).selected);
            cells.get(i).setImageBitmap(nt);
            Bitmap old = thumbs.set(i, nt);
            if (old != null && !old.isRecycled()) old.recycle();
        }
    }

    private void updatePickerHeader(TextView header, List<Models.Track> tracks,
                                    boolean showPhotoCount) {
        int sel = 0;
        boolean allFaces = !tracks.isEmpty();
        java.util.HashSet<Integer> scopes = new java.util.HashSet<>();
        for (Models.Track t : tracks) {
            if (t.selected) sel++;
            if (t.kind != Models.Kind.FACE) allFaces = false;
            scopes.add(t.scopeIndex);
        }
        String found;
        if (showPhotoCount && scopes.size() > 1) {
            // Batch scope: make it explicit that the count spans photos.
            found = tracks.size() + " in "
                    + plural(scopes.size(), "photo", "photos");
        } else {
            found = allFaces
                    ? plural(tracks.size(), "face found", "faces found")
                    : tracks.size() + " found";
        }
        header.setText(found + " · " + sel + " selected");
    }

    /** "Photo 2 · IMG_1234.jpg" for the batch picker section headers. */
    private String photoLabel(int scope) {
        String prefix = "Photo " + (scope + 1);
        if (scope < 0 || scope >= p.media.size()) return prefix;
        String name = p.media.get(scope).displayName;
        if (name == null || name.trim().isEmpty()) return prefix;
        return prefix + " · " + name.trim();
    }

    private TextView pickerPhotoHeader(int scope) {
        TextView tv = new TextView(this);
        tv.setText(photoLabel(scope));
        tv.setTextSize(12);
        tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
        tv.setTextColor(col(R.color.on_surface));
        tv.setSingleLine(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        lp.bottomMargin = dp(2);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void renameDialog() {
        EditText input = new EditText(this);
        input.setText(p.name);
        input.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("Project name")
                .setView(input)
                .setPositiveButton("Save", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!name.isEmpty()) {
                        p.name = name;
                        tvName.setText(name);
                        saveProject();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------------- photo strip ----------------

    private void buildPhotoStrip() {
        photoStripInner.removeAllViews();
        stripThumbs.clear();
        File first = store.mediaFile(p, p.media.get(0));
        for (int i = 0; i < p.media.size(); i++) {
            final int idx = i;
            ImageView iv = new ImageView(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(56), dp(56));
            lp.rightMargin = dp(8);
            iv.setLayoutParams(lp);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setClipToOutline(true);
            iv.setOnClickListener(v -> switchScope(idx));
            photoStripInner.addView(iv);
            stripThumbs.add(iv);
        }
        updateStripHighlight();
        bg.execute(() -> {
            for (int i = 0; i < p.media.size(); i++) {
                Bitmap thumb = MediaUtil.decodePhoto(store.mediaFile(p, p.media.get(i)), 160);
                if (thumb == null && i == 0) thumb = MediaUtil.grabFrame(first, 0, 160);
                final Bitmap t = thumb;
                final int idx = i;
                main.post(() -> {
                    if (t != null && idx < stripThumbs.size()) stripThumbs.get(idx).setImageBitmap(t);
                });
            }
        });
    }

    private void updateStripHighlight() {
        for (int i = 0; i < stripThumbs.size(); i++) {
            ImageView iv = stripThumbs.get(i);
            GradientDrawable base = new GradientDrawable();
            base.setColor(col(R.color.editor_control));
            base.setCornerRadius(dp(10));
            iv.setBackground(base);
            iv.setClipToOutline(true);
            if (i == scopeIndex) {
                GradientDrawable ring = new GradientDrawable();
                ring.setColor(Color.TRANSPARENT);
                ring.setStroke(dp(3), col(R.color.editor_accent));
                ring.setCornerRadius(dp(10));
                iv.setForeground(ring);
            } else {
                iv.setForeground(null);
            }
        }
    }

    private void switchScope(int idx) {
        if (idx == scopeIndex) return;
        scopeIndex = idx;
        selectedTrackId = -1;
        currentTimeMs = 0;
        updateStripHighlight();
        loadGen++;
        loadBaseAsync();
        buildPanel();
    }

    // ---------------- playback ----------------

    private void startPlaying() {
        if (playing) return;
        playing = true;
        final int gen = ++playGen;
        btnPlay.setImageResource(R.drawable.ic_pause);
        btnPlay.setContentDescription("Pause");
        long duration = p.media.get(0).durationMs;
        if (currentTimeMs >= duration) currentTimeMs = 0;
        final long startWall = System.currentTimeMillis();
        final long startPos = currentTimeMs;
        new Thread(() -> {
          try {
            while (playing && gen == playGen) {
                long target = startPos + (System.currentTimeMillis() - startWall);
                if (target >= duration) {
                    main.post(() -> {
                        currentTimeMs = duration;
                        stopPlaying();
                        updateTimeLabel();
                        loadFrameAtAsync(duration - 1);
                    });
                    break;
                }
                Bitmap frame = frameAt(target, 960);
                if (frame == null) break;
                Bitmap effected = renderEffected(frame, target, -1);
                if (effected == null) break;
                final long tt = target;
                main.post(() -> {
                    if (gen != playGen) { effected.recycle(); return; }
                    currentTimeMs = tt;
                    baseBitmap = frame;
                    if (previewBitmap != null) previewBitmap.recycle();
                    previewBitmap = effected;
                    editorView.setImage(effected);
                    updateOverlayBoxes();
                    updatingSeek = true;
                    seekTimeline.setProgress((int) tt);
                    updatingSeek = false;
                    updateTimeLabel();
                });
                try { Thread.sleep(5); } catch (InterruptedException e) { break; }
            }
          } catch (Exception ignored) {
            // Frame grab/render raced a recycle or the activity is going away.
          } finally {
            main.post(() -> { if (gen == playGen) stopPlaying(); });
          }
        }).start();
    }

    private void stopPlaying() {
        if (!playing) return;
        playing = false;
        playGen++;
        if (btnPlay != null) {
            btnPlay.setImageResource(R.drawable.ic_play);
            btnPlay.setContentDescription("Play");
        }
    }

    private void updateTimeLabel() {
        if (tvTime == null) return;
        long dur = p.media.isEmpty() ? 0 : p.media.get(0).durationMs;
        tvTime.setText(formatTime(currentTimeMs) + " / " + formatTime(dur));
    }

    static String formatTime(long ms) {
        long s = ms / 1000;
        return String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }

    // ---------------- voice ----------------

    private File origWavFile() {
        return new File(store.dir(p.id), "audio_orig.wav");
    }

    private void prepVoiceAnalysis() {
        bg.execute(() -> {
            try {
                File wav = origWavFile();
                if (!wav.exists() || wav.length() <= 44) {
                    if (!MediaUtil.hasAudioTrack(currentMediaFile())) {
                        speechInfo = new VoiceProcessor.SpeechInfo();
                        speechInfo.hasSpeech = false;
                        voiceReady = true;
                        main.post(this::buildPanel);
                        return;
                    }
                    if (!VoiceProcessor.decodeAudioToWav(currentMediaFile(), wav)) {
                        speechInfo = new VoiceProcessor.SpeechInfo();
                        voiceReady = true;
                        main.post(this::buildPanel);
                        return;
                    }
                }
                speechInfo = VoiceProcessor.analyzeSpeech(wav);
                voiceReady = true;
                main.post(this::buildPanel);
            } catch (Exception e) {
                voiceReady = true;
                main.post(this::buildPanel);
            }
        });
    }

    private void previewVoice() {
        if (p.voiceEffect == Models.VoiceEffect.NONE) {
            Toast.makeText(this, "Pick a voice effect first (Deep, High, Robot or Custom).",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!voiceReady) {
            Toast.makeText(this, "Analyzing audio…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (speechInfo != null && !speechInfo.hasSpeech) {
            Toast.makeText(this, "No speech found in this video's audio.", Toast.LENGTH_LONG).show();
            return;
        }
        stopPreviewPlayer();
        bg.execute(() -> {
            try {
                File wav = origWavFile();
                if (!wav.exists()) {
                    main.post(() -> Toast.makeText(this, "No speech found in this video's audio.",
                            Toast.LENGTH_LONG).show());
                    return;
                }
                File out = new File(getCacheDir(), "voice_preview.wav");
                File made = VoiceProcessor.makePreview(wav, out, p);
                if (made == null) {
                    main.post(() -> Toast.makeText(this, "No speech found in this video's audio.",
                            Toast.LENGTH_LONG).show());
                    return;
                }
                main.post(() -> {
                    try {
                        previewPlayer = new MediaPlayer();
                        previewPlayer.setDataSource(out.getAbsolutePath());
                        previewPlayer.prepare();
                        previewPlayer.setOnCompletionListener(mp -> stopPreviewPlayer());
                        previewPlayer.start();
                    } catch (Exception e) {
                        Toast.makeText(this, "Preview failed.", Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Exception e) {
                main.post(() -> Toast.makeText(this, "Preview failed.", Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void stopPreviewPlayer() {
        if (previewPlayer != null) {
            try { previewPlayer.stop(); } catch (Exception ignored) {}
            try { previewPlayer.release(); } catch (Exception ignored) {}
            previewPlayer = null;
        }
    }

    // ---------------- lifecycle ----------------

    @Override protected void onPause() {
        super.onPause();
        stopPlaying();
        stopPreviewPlayer();
        saveProject();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        stopPlaying();
        stopPreviewPlayer();
        bg.shutdownNow();
        synchronized (frameCache) {
            for (Bitmap b : frameCache.values()) if (b != null && !b.isRecycled()) b.recycle();
            frameCache.clear();
        }
        if (previewBitmap != null && !previewBitmap.isRecycled()) previewBitmap.recycle();
        for (Bitmap b : maskCache.values()) {
            if (b != null && !b.isRecycled()) b.recycle();
        }
        maskCache.clear();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
