package com.blurify.lite.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import com.blurify.lite.core.Models;
import com.blurify.lite.core.NfRect;

import java.util.ArrayList;
import java.util.List;

/**
 * Editor canvas: shows the (effected) preview bitmap with detection boxes
 * overlaid — green for unselected, red for selected, as in the traced app.
 * Gestures: pinch zoom + pan, tap a box to select/deselect, drag to move,
 * drag a corner handle to resize, double-tap for per-box overrides,
 * drag-to-draw a manual box (when armed), paint strokes (reveal/hide).
 * All editing math is in normalized image coordinates.
 */
public class EditorView extends View {

    public static final int PAINT_NONE = 0;
    public static final int PAINT_REVEAL = 1;
    public static final int PAINT_HIDE = 2;

    public interface Listener {
        void onTapBox(int trackId);            // -1 = tapped empty area
        void onBoxMoved(int trackId, NfRect rect);
        void onBoxResized(int trackId, NfRect rect);
        void onBoxCreated(NfRect rect);
        void onDoubleTapBox(int trackId);
        void onStrokeFinished(Models.Stroke stroke);
    }

    public static final class DrawBox {
        public int id;
        public NfRect rect;
        /** Blur applied (red). Green = detected but not hiding. */
        public boolean selected;
        /** Focused for editing: shows resize handles. */
        public boolean focused;
        public DrawBox(int id, NfRect rect, boolean selected) {
            this.id = id; this.rect = rect; this.selected = selected;
        }
        public DrawBox(int id, NfRect rect, boolean selected, boolean focused) {
            this.id = id; this.rect = rect; this.selected = selected; this.focused = focused;
        }
    }

    private Bitmap image;
    private final List<DrawBox> boxes = new ArrayList<>();
    private Listener listener;

    private float scale = 1f, tx = 0f, ty = 0f;
    private boolean fitted = false;
    private float fitScale = 1f;

    private boolean createMode = false;
    private int paintMode = PAINT_NONE;
    private float brushRadiusNorm = 0.03f;

    // gesture state
    private final ScaleGestureDetector scaleDetector;
    private int gesture = 0; // 0 none, 1 pan, 2 moveBox, 3 resizeBox, 4 create, 5 paint
    private float downX, downY, lastX, lastY;
    private long downTime;
    private int activeBoxId = -1;
    private NfRect boxStartRect;
    private float boxStartImgX, boxStartImgY;
    private int resizeCorner = -1; // 0=TL 1=TR 2=BL 3=BR
    private float createStartNx, createStartNy;
    private NfRect creatingRect;
    private final List<Float> strokeXY = new ArrayList<>();

    private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public EditorView(Context ctx) { this(ctx, null); }

    public EditorView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.OnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                float factor = d.getScaleFactor();
                float newScale = clamp(scale * factor, fitScale * 0.5f, fitScale * 12f);
                float realFactor = newScale / scale;
                float fx = d.getFocusX(), fy = d.getFocusY();
                tx = fx - (fx - tx) * realFactor;
                ty = fy - (fy - ty) * realFactor;
                scale = newScale;
                gesture = 0;
                invalidate();
                return true;
            }
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { gesture = 0; return true; }
            @Override public void onScaleEnd(ScaleGestureDetector d) {}
        });
        boxPaint.setStyle(Paint.Style.STROKE);
        boxPaint.setStrokeWidth(3f);
        fillPaint.setStyle(Paint.Style.FILL);
        handlePaint.setStyle(Paint.Style.FILL_AND_STROKE);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
    }

    public void setListener(Listener l) { listener = l; }

    public void setCreateMode(boolean on) {
        createMode = on;
        creatingRect = null;
        if (on) setPaintMode(PAINT_NONE);
        invalidate();
    }

    public void setPaintMode(int mode) {
        paintMode = mode;
        strokeXY.clear();
        if (mode != PAINT_NONE) setCreateMode(false);
        invalidate();
    }

    public int getPaintMode() { return paintMode; }
    public boolean isCreateMode() { return createMode; }

    public void setBrushRadiusNorm(float r) { brushRadiusNorm = r; }

    public void setImage(Bitmap bmp) {
        Bitmap old = image;
        image = bmp;
        if (bmp != null && (old == null || old.getWidth() != bmp.getWidth() || old.getHeight() != bmp.getHeight())) {
            fitted = false;
        }
        ensureFit();
        invalidate();
    }

    public void setBoxes(List<DrawBox> newBoxes) {
        boxes.clear();
        if (newBoxes != null) boxes.addAll(newBoxes);
        invalidate();
    }

    public void resetTransform() {
        fitted = false;
        ensureFit();
        invalidate();
    }

    private void ensureFit() {
        if (fitted || image == null || getWidth() == 0 || getHeight() == 0) return;
        float s = Math.min(getWidth() / (float) image.getWidth(),
                getHeight() / (float) image.getHeight());
        fitScale = s;
        scale = s;
        tx = (getWidth() - image.getWidth() * s) * 0.5f;
        ty = (getHeight() - image.getHeight() * s) * 0.5f;
        fitted = true;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        fitted = false;
        ensureFit();
    }

    private float toImgX(float vx) { return (vx - tx) / scale; }
    private float toImgY(float vy) { return (vy - ty) / scale; }
    private float toNormX(float vx) { return image != null ? toImgX(vx) / image.getWidth() : 0; }
    private float toNormY(float vy) { return image != null ? toImgY(vy) / image.getHeight() : 0; }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        ensureFit();
        canvas.drawColor(Color.parseColor("#0B1220"));
        if (image == null) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.WHITE);
            p.setTextSize(44f);
            p.setTextAlign(Paint.Align.CENTER);
            canvas.drawText("Loading…", getWidth() / 2f, getHeight() / 2f, p);
            return;
        }
        canvas.save();
        canvas.translate(tx, ty);
        canvas.scale(scale, scale);
        canvas.drawBitmap(image, 0, 0, null);
        int iw = image.getWidth(), ih = image.getHeight();
        float density = getResources().getDisplayMetrics().density;
        boxPaint.setStrokeWidth(Math.max(1.5f, 3f * density / scale));
        // Paint stroke preview.
        if (paintMode != PAINT_NONE && strokeXY.size() >= 2) {
            strokePaint.setColor(paintMode == PAINT_REVEAL
                    ? Color.argb(200, 255, 255, 255) : Color.argb(200, 255, 235, 59));
            strokePaint.setStrokeWidth(Math.max(2f, brushRadiusNorm * iw * 2));
            Path path = new Path();
            path.moveTo(strokeXY.get(0) * iw, strokeXY.get(1) * ih);
            for (int i = 2; i + 1 < strokeXY.size(); i += 2) {
                path.lineTo(strokeXY.get(i) * iw, strokeXY.get(i + 1) * ih);
            }
            canvas.drawPath(path, strokePaint);
        }
        // Creating rect preview.
        if (creatingRect != null) {
            boxPaint.setColor(Color.YELLOW);
            canvas.drawRect(creatingRect.l * iw, creatingRect.t * ih,
                    creatingRect.r * iw, creatingRect.b * ih, boxPaint);
        }
        // Boxes.
        for (DrawBox b : boxes) {
            float l = b.rect.l * iw, t = b.rect.t * ih;
            float r = b.rect.r * iw, bb = b.rect.b * ih;
            boxPaint.setColor(b.selected ? Color.parseColor("#EF4444") : Color.parseColor("#22C55E"));
            canvas.drawRect(l, t, r, bb, boxPaint);
            if (b.focused) {
                fillPaint.setColor(Color.argb(28, 229, 57, 53));
                canvas.drawRect(l, t, r, bb, fillPaint);
                float hs = Math.max(10f, 14f * density / scale);
                handlePaint.setColor(Color.WHITE);
                handlePaint.setStrokeWidth(Math.max(1f, 2f * density / scale));
                float[][] corners = {{l, t}, {r, t}, {l, bb}, {r, bb}};
                for (float[] c : corners) {
                    canvas.drawRect(c[0] - hs / 2, c[1] - hs / 2, c[0] + hs / 2, c[1] + hs / 2, handlePaint);
                }
            }
        }
        canvas.restore();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        scaleDetector.onTouchEvent(e);
        if (image == null) return true;
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = lastX = x;
                downY = lastY = y;
                downTime = System.currentTimeMillis();
                float nx = toNormX(x), ny = toNormY(y);
                if (paintMode != PAINT_NONE) {
                    gesture = 5;
                    strokeXY.clear();
                    strokeXY.add(nx); strokeXY.add(ny);
                } else if (createMode) {
                    gesture = 4;
                    createStartNx = nx; createStartNy = ny;
                    creatingRect = new NfRect(nx, ny, nx, ny);
                } else {
                    int corner = hitCorner(nx, ny);
                    if (corner >= 0) {
                        gesture = 3;
                        resizeCorner = corner;
                        boxStartRect = new NfRect(findBox(activeBoxId).rect);
                        boxStartImgX = nx; boxStartImgY = ny;
                    } else {
                        DrawBox hit = hitBox(nx, ny);
                        if (hit != null) {
                            gesture = 2;
                            activeBoxId = hit.id;
                            boxStartRect = new NfRect(hit.rect);
                            boxStartImgX = nx; boxStartImgY = ny;
                        } else {
                            gesture = 1; // pan (or tap on empty)
                        }
                    }
                }
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (scaleDetector.isInProgress()) { gesture = 0; return true; }
                float dx = x - lastX, dy = y - lastY;
                lastX = x; lastY = y;
                if (gesture == 1) {
                    tx += dx; ty += dy;
                } else if (gesture == 2 && boxStartRect != null) {
                    float dnx = toNormX(x) - boxStartImgX;
                    float dny = toNormY(y) - boxStartImgY;
                    DrawBox b = findBox(activeBoxId);
                    if (b != null) {
                        b.rect = boxStartRect.translated(dnx, dny);
                    }
                } else if (gesture == 3 && boxStartRect != null) {
                    float nx = toNormX(x), ny = toNormY(y);
                    DrawBox b = findBox(activeBoxId);
                    if (b != null) {
                        NfRect r = new NfRect(boxStartRect);
                        switch (resizeCorner) {
                            case 0: r.l = nx; r.t = ny; break;
                            case 1: r.r = nx; r.t = ny; break;
                            case 2: r.l = nx; r.b = ny; break;
                            case 3: r.r = nx; r.b = ny; break;
                        }
                        normalizeRect(r);
                        if (r.isValid()) b.rect = r;
                    }
                } else if (gesture == 4) {
                    float nx = toNormX(x), ny = toNormY(y);
                    creatingRect = new NfRect(
                            Math.min(createStartNx, nx), Math.min(createStartNy, ny),
                            Math.max(createStartNx, nx), Math.max(createStartNy, ny));
                    creatingRect.clamp01();
                } else if (gesture == 5) {
                    float nx = toNormX(x), ny = toNormY(y);
                    int n = strokeXY.size();
                    if (n >= 2) {
                        float px = strokeXY.get(n - 2), py = strokeXY.get(n - 1);
                        float ddx = nx - px, ddy = ny - py;
                        if (ddx * ddx + ddy * ddy > 0.0000004f) {
                            strokeXY.add(nx); strokeXY.add(ny);
                        }
                    } else {
                        strokeXY.add(nx); strokeXY.add(ny);
                    }
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                boolean isUp = e.getActionMasked() == MotionEvent.ACTION_UP;
                float tapSlop = Math.max(14f,
                        12f * getResources().getDisplayMetrics().density);
                float downDist = (float) Math.hypot(x - downX, y - downY);
                boolean quick = System.currentTimeMillis() - downTime < 450;
                boolean isTap = downDist < tapSlop && quick && gesture == 1;
                // A tap (not a drag) on a box must select/toggle it — previously
                // every box touch became a drag, so taps never selected anything.
                boolean boxTap = isUp && (gesture == 2 || gesture == 3)
                        && downDist < tapSlop && quick;
                if (boxTap && listener != null) {
                    int id = activeBoxId;
                    DrawBox b = findBox(id);
                    if (b != null && boxStartRect != null) b.rect = new NfRect(boxStartRect);
                    long now = System.currentTimeMillis();
                    if (id == lastTapBoxId && now - lastTapTime < 400) {
                        listener.onDoubleTapBox(id);
                        lastTapBoxId = -1;
                        lastTapTime = 0;
                    } else {
                        listener.onTapBox(id);
                        lastTapBoxId = id;
                        lastTapTime = now;
                    }
                } else if (gesture == 2 && listener != null) {
                    DrawBox b = findBox(activeBoxId);
                    if (b != null) listener.onBoxMoved(b.id, new NfRect(b.rect));
                } else if (gesture == 3 && listener != null) {
                    DrawBox b = findBox(activeBoxId);
                    if (b != null) listener.onBoxResized(b.id, new NfRect(b.rect));
                } else if (gesture == 4 && listener != null) {
                    if (creatingRect != null && creatingRect.w() > 0.01f && creatingRect.h() > 0.01f) {
                        listener.onBoxCreated(new NfRect(creatingRect));
                    }
                    creatingRect = null;
                    setCreateMode(false);
                } else if (gesture == 5 && listener != null) {
                    if (strokeXY.size() >= 2) {
                        Models.Stroke s = new Models.Stroke(brushRadiusNorm);
                        s.xy.addAll(strokeXY);
                        listener.onStrokeFinished(s);
                    }
                    strokeXY.clear();
                } else if (isTap && listener != null) {
                    float nx = toNormX(x), ny = toNormY(y);
                    DrawBox hit = hitBox(nx, ny);
                    // Double-tap detection: two quick taps on same selected box.
                    long now = System.currentTimeMillis();
                    if (hit != null && lastTapBoxId == hit.id && now - lastTapTime < 400) {
                        listener.onDoubleTapBox(hit.id);
                        lastTapBoxId = -1;
                        lastTapTime = 0;
                    } else {
                        listener.onTapBox(hit != null ? hit.id : -1);
                        lastTapBoxId = hit != null ? hit.id : -1;
                        lastTapTime = now;
                    }
                }
                gesture = 0;
                activeBoxId = findBox(activeBoxId) != null ? activeBoxId : -1;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                invalidate();
                return true;
            }
        }
        return true;
    }

    private long lastTapTime = 0;
    private int lastTapBoxId = -1;

    private DrawBox findBox(int id) {
        for (DrawBox b : boxes) if (b.id == id) return b;
        return null;
    }

    private DrawBox hitBox(float nx, float ny) {
        for (int i = boxes.size() - 1; i >= 0; i--) {
            DrawBox b = boxes.get(i);
            if (b.rect.contains(nx, ny)) return b;
        }
        return null;
    }

    private int hitCorner(float nx, float ny) {
        DrawBox sel = null;
        for (DrawBox b : boxes) if (b.focused) sel = b;
        if (sel == null) return -1;
        activeBoxId = sel.id;
        float density = getResources().getDisplayMetrics().density;
        float tol = Math.max(0.015f, Math.min(0.06f,
                (24f * density) / Math.max(0.01f, scale) / Math.max(1, image.getWidth())));
        float[][] corners = {{sel.rect.l, sel.rect.t}, {sel.rect.r, sel.rect.t},
                {sel.rect.l, sel.rect.b}, {sel.rect.r, sel.rect.b}};
        for (int i = 0; i < 4; i++) {
            if (Math.abs(nx - corners[i][0]) <= tol && Math.abs(ny - corners[i][1]) <= tol) {
                return i;
            }
        }
        return -1;
    }

    private static void normalizeRect(NfRect r) {
        if (r.r < r.l) { float t = r.l; r.l = r.r; r.r = t; }
        if (r.b < r.t) { float t = r.t; r.t = r.b; r.b = t; }
        r.clamp01();
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : Math.min(v, hi);
    }
}
