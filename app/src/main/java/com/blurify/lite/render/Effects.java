package com.blurify.lite.render;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;

import com.blurify.lite.core.Models;
import com.blurify.lite.core.NfRect;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The hide-effect renderer shared by preview and export (the traced app has
 * dispatching preview/native renderers with identical semantics).
 *
 * Styles: Gaussian blur (downscale+bilinear upscale, intensity -> kernel
 * size), Pixelate (downscale + nearest upscale), Black & white (luminance
 * color matrix), Solid color, Emoji (system emoji glyph drawn over the box).
 * Shape: rectangle, oval, or a full-frame alpha mask (person segmentation /
 * painted mask), with reveal strokes erased from the mask.
 *
 * "Keep selected sharp" inverts selection: the effect is applied to the
 * whole frame, then the selected regions are punched back out.
 */
public final class Effects {
    private Effects() {}

    public static final class Region {
        public NfRect rect;                 // normalized, already scaled
        public Bitmap mask;                 // nullable full-frame alpha mask
        public List<Models.Stroke> reveal;  // nullable strokes erased from mask
        public Models.EffectStyle style;    // nullable override
        public Integer colorOverride;
        public String emojiOverride;
    }

    /** Build render regions for a project at a moment in time. */
    public static List<Region> regionsFor(Models.Project p, long tMs, int scopeIndex,
                                          Map<Integer, Bitmap> trackMasks) {
        List<Region> out = new ArrayList<>();
        for (Models.Track t : p.tracks) {
            if (t.scopeIndex != scopeIndex) continue;
            if (!t.selected || t.hidden) continue;
            if (!t.isActiveAt(tMs)) continue;
            NfRect r = t.rectAt(tMs);
            if (r == null) continue;
            Float scale = p.trackScales.get(t.id);
            if (scale != null) r = r.scaled(scale);
            // Global Face size slider applies to all face tracks.
            if (t.kind == Models.Kind.FACE && p.faceScale > 0 && p.faceScale != 1f) {
                r = r.scaled(p.faceScale);
            }
            Region reg = new Region();
            reg.rect = r;
            if (trackMasks != null) reg.mask = trackMasks.get(t.id);
            reg.reveal = p.revealStrokes.get(t.id);
            reg.colorOverride = p.trackColors.get(t.id);
            reg.emojiOverride = p.trackEmojis.get(t.id);
            out.add(reg);
        }
        return out;
    }

    /** Return a mutable copy of bmp (recycling the original if a copy was
     *  needed). Decoded/scaled/rotated bitmaps are immutable in Android and
     *  cannot be passed to Canvas(Bitmap) — every bitmap we draw on must go
     *  through here first. */
    public static Bitmap ensureMutable(Bitmap bmp) {
        if (bmp == null || bmp.isMutable()) return bmp;
        Bitmap copy = bmp.copy(Bitmap.Config.ARGB_8888, true);
        if (copy == null) return bmp;
        bmp.recycle();
        return copy;
    }

    /** Apply all regions to a mutable bitmap (same size as the source frame).
     *  Callers must pass a mutable bitmap (see ensureMutable). */
    public static void apply(Bitmap src, Models.Project p, List<Region> regions) {
        if (src != null && !src.isMutable()) {
            throw new IllegalArgumentException(
                    "Effects.apply requires a mutable bitmap (use Effects.ensureMutable)");
        }
        if (src == null || regions == null || regions.isEmpty()) return;
        if (p.keepSelectedSharp) {
            applyKeepSharp(src, p, regions);
            return;
        }
        for (Region reg : regions) {
            applyRegion(src, p, reg);
        }
    }

    private static void applyKeepSharp(Bitmap src, Models.Project p, List<Region> regions) {
        int w = src.getWidth(), h = src.getHeight();
        // Always composite in ARGB_8888 with alpha enabled: decoded photos
        // report hasAlpha=false (and some video frames decode as RGB_565), so
        // copying the source config makes the punched-out holes render as
        // opaque black over the dark editor canvas.
        Bitmap effected = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas base = new Canvas(effected);
        base.drawBitmap(src, 0, 0, null);
        effected.setHasAlpha(true);
        Region whole = new Region();
        whole.rect = new NfRect(0, 0, 1, 1);
        applyRegionToWhole(effected, p, whole);
        // Mask: opaque everywhere except the selected regions.
        Bitmap mask = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas mc = new Canvas(mask);
        mc.drawColor(0xFFFFFFFF);
        Paint erase = new Paint();
        erase.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        erase.setAntiAlias(true);
        for (Region reg : regions) {
            if (reg.mask != null && reg.mask.getWidth() == w && reg.mask.getHeight() == h) {
                Bitmap m = revealedMask(reg, w, h);
                mc.drawBitmap(m, 0, 0, erase);
                if (m != reg.mask) m.recycle();
            } else {
                RectF rf = toPixelRect(reg.rect, w, h);
                mc.save();
                Path path = shapePath(rf, p.maskShape);
                mc.clipPath(path);
                mc.drawRect(rf.left, rf.top, rf.right, rf.bottom, erase);
                mc.restore();
            }
        }
        Canvas ec = new Canvas(effected);
        Paint dstIn = new Paint();
        dstIn.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        ec.drawBitmap(mask, 0, 0, dstIn);
        Canvas sc = new Canvas(src);
        sc.drawBitmap(effected, 0, 0, null);
        effected.recycle();
        mask.recycle();
    }

    private static void applyRegionToWhole(Bitmap src, Models.Project p, Region reg) {
        // Whole-frame effect without shape clipping.
        Bitmap patch = makeEffectPatch(src, 0, 0, src.getWidth(), src.getHeight(), p, reg, p.intensity);
        Canvas c = new Canvas(src);
        c.drawBitmap(patch, 0, 0, null);
        patch.recycle();
    }

    private static void applyRegion(Bitmap src, Models.Project p, Region reg) {
        int w = src.getWidth(), h = src.getHeight();
        RectF box = toPixelRect(reg.rect, w, h);
        if (box.width() < 2 || box.height() < 2) return;
        // Expand sampling area so blur/pixelate edges do not leak sharp pixels.
        float padX = box.width() * 0.06f, padY = box.height() * 0.06f;
        int x0 = clampInt((int) (box.left - padX), 0, w - 1);
        int y0 = clampInt((int) (box.top - padY), 0, h - 1);
        int x1 = clampInt((int) (box.right + padX), x0 + 1, w);
        int y1 = clampInt((int) (box.bottom + padY), y0 + 1, h);
        int pw = x1 - x0, ph = y1 - y0;
        if (pw < 2 || ph < 2) return;

        Bitmap patch = makeEffectPatch(src, x0, y0, pw, ph, p, reg, p.intensity);
        patch = ensureMutable(patch); // crops/scaled bitmaps may be immutable
        // Alpha: shape or mask, cropped to the patch.
        Bitmap alpha = buildAlpha(reg, p, pw, ph, x0, y0,
                new RectF(box.left - x0, box.top - y0, box.right - x0, box.bottom - y0), w, h);
        Canvas pc = new Canvas(patch);
        Paint dstIn = new Paint();
        dstIn.setAntiAlias(true);
        dstIn.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        pc.drawBitmap(alpha, 0, 0, dstIn);
        alpha.recycle();
        Canvas c = new Canvas(src);
        c.drawBitmap(patch, x0, y0, null);
        patch.recycle();
    }

    private static Bitmap buildAlpha(Region reg, Models.Project p, int pw, int ph,
                                     int offX, int offY, RectF localBox, int frameW, int frameH) {
        Bitmap alpha;
        if (reg.mask != null && reg.mask.getWidth() == frameW && reg.mask.getHeight() == frameH) {
            Bitmap revealed = revealedMask(reg, frameW, frameH);
            alpha = Bitmap.createBitmap(revealed, offX, offY, pw, ph);
            if (revealed != reg.mask) revealed.recycle();
            return alpha;
        }
        // ARGB (not ALPHA_8): DST_IN compositing against an alpha-only
        // bitmap is unreliable on some devices, which made OVAL shapes
        // render as rectangles.
        alpha = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(alpha);
        Paint paint = new Paint();
        paint.setColor(0xFFFFFFFF);
        paint.setAntiAlias(true);
        Path path = shapePath(localBox, p.maskShape);
        c.drawPath(path, paint);
        return alpha;
    }

    /** Copy of the region mask with reveal strokes erased (paint to uncover). */
    private static Bitmap revealedMask(Region reg, int w, int h) {
        if (reg.reveal == null || reg.reveal.isEmpty()) return reg.mask;
        Bitmap.Config cfg = reg.mask.getConfig() != null ? reg.mask.getConfig() : Bitmap.Config.ARGB_8888;
        Bitmap copy = reg.mask.copy(cfg, true);
        if (copy == null) return reg.mask;
        Canvas c = new Canvas(copy);
        Paint paint = new Paint();
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStyle(Paint.Style.STROKE);
        for (Models.Stroke s : reg.reveal) {
            paint.setStrokeWidth(Math.max(1f, s.radius * w));
            Path path = strokePath(s, w, h);
            c.drawPath(path, paint);
        }
        return copy;
    }

    public static Path strokePath(Models.Stroke s, int w, int h) {
        Path path = new Path();
        List<Float> xy = s.xy;
        if (xy.size() < 2) return path;
        path.moveTo(xy.get(0) * w, xy.get(1) * h);
        for (int i = 2; i + 1 < xy.size(); i += 2) {
            path.lineTo(xy.get(i) * w, xy.get(i + 1) * h);
        }
        return path;
    }

    /** Render one effect patch for the given frame crop. */
    static Bitmap makeEffectPatch(Bitmap src, int x, int y, int pw, int ph,
                                  Models.Project p, Region reg, float intensity) {
        Models.EffectStyle style = reg.style != null ? reg.style : p.effectStyle;
        Bitmap crop = Bitmap.createBitmap(src, x, y, pw, ph);
        switch (style) {
            case BLACK_WHITE: {
                Bitmap out = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(out);
                Paint paint = new Paint();
                paint.setColorFilter(new ColorMatrixColorFilter(grayscaleMatrix()));
                c.drawBitmap(crop, 0, 0, paint);
                crop.recycle();
                return out;
            }
            case SOLID: {
                int color = reg.colorOverride != null ? reg.colorOverride : p.solidColor;
                Bitmap out = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(out);
                c.drawColor(color);
                crop.recycle();
                return out;
            }
            case EMOJI: {
                Bitmap out = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(out);
                String emoji = reg.emojiOverride != null ? reg.emojiOverride : p.emoji;
                Paint paint = new Paint();
                paint.setTypeface(Typeface.DEFAULT);
                paint.setTextAlign(Paint.Align.CENTER);
                float size = Math.min(pw, ph) * 0.98f;
                paint.setTextSize(size);
                paint.setColor(0xFF000000);
                Paint.FontMetrics fm = paint.getFontMetrics();
                float cy = ph * 0.5f - (fm.ascent + fm.descent) * 0.5f;
                c.drawText(emoji, pw * 0.5f, cy, paint);
                crop.recycle();
                return out;
            }
            case PIXELATE: {
                float blockFrac = 0.03f + intensity * 0.16f; // of patch width
                int block = Math.max(3, (int) (pw * blockFrac));
                int dw = Math.max(1, pw / block), dh = Math.max(1, ph / block);
                Bitmap small = Bitmap.createScaledBitmap(crop, dw, dh, true);
                crop.recycle();
                Bitmap out = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(out);
                Paint nearest = new Paint();
                nearest.setFilterBitmap(false);
                c.drawBitmap(small, null, new Rect(0, 0, pw, ph), nearest);
                small.recycle();
                return out;
            }
            case GAUSSIAN:
            default: {
                // True smooth Gaussian blur at native patch resolution:
                // three sliding-window box-blur passes approximate a Gaussian
                // kernel closely and run in O(w*h) regardless of radius.
                // (The previous downscale+upscale trick looked pixelated.)
                // Radius scales with frame width, so the same intensity looks
                // identical in the preview and the full-res export.
                float frameW = src.getWidth();
                int radius = (int) Math.round(
                        frameW * (0.0009f + intensity * 0.0075f));
                radius = Math.max(1, Math.min(100, radius));
                Bitmap out = gaussianBlur(crop, radius);
                if (out != crop) crop.recycle();
                return out;
            }
        }
    }

    /** Smooth Gaussian-like blur: 3 separable box-blur passes (H+V each)
     *  with a sliding window and edge clamping. O(w*h) for any radius. */
    static Bitmap gaussianBlur(Bitmap crop, int radius) {
        int w = crop.getWidth(), h = crop.getHeight();
        if (w < 3 || h < 3 || radius < 1) {
            Bitmap copy = crop.copy(Bitmap.Config.ARGB_8888, true);
            return copy != null ? copy : crop;
        }
        int[] px = new int[w * h];
        crop.getPixels(px, 0, w, 0, 0, w, h);
        int[] tmp = new int[w * h];
        for (int pass = 0; pass < 3; pass++) {
            boxBlurHorizontal(px, tmp, w, h, radius);
            boxBlurVertical(tmp, px, w, h, radius);
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out = ensureMutable(out);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    static void boxBlurHorizontal(int[] src, int[] dst, int w, int h, int r) {
        int count = 2 * r + 1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int sa = 0, sr = 0, sg = 0, sb = 0;
            for (int k = -r; k <= r; k++) {
                int cx = k < 0 ? 0 : Math.min(k, w - 1);
                int c = src[row + cx];
                sa += (c >>> 24) & 0xFF;
                sr += (c >> 16) & 0xFF;
                sg += (c >> 8) & 0xFF;
                sb += c & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                dst[row + x] = ((sa / count) << 24) | ((sr / count) << 16)
                        | ((sg / count) << 8) | (sb / count);
                int left = x - r;
                if (left < 0) left = 0;
                int right = x + r + 1;
                if (right > w - 1) right = w - 1;
                int cl = src[row + left];
                int cr = src[row + right];
                sa += ((cr >>> 24) & 0xFF) - ((cl >>> 24) & 0xFF);
                sr += ((cr >> 16) & 0xFF) - ((cl >> 16) & 0xFF);
                sg += ((cr >> 8) & 0xFF) - ((cl >> 8) & 0xFF);
                sb += (cr & 0xFF) - (cl & 0xFF);
            }
        }
    }

    static void boxBlurVertical(int[] src, int[] dst, int w, int h, int r) {
        int count = 2 * r + 1;
        for (int x = 0; x < w; x++) {
            int sa = 0, sr = 0, sg = 0, sb = 0;
            for (int k = -r; k <= r; k++) {
                int cy = k < 0 ? 0 : Math.min(k, h - 1);
                int c = src[cy * w + x];
                sa += (c >>> 24) & 0xFF;
                sr += (c >> 16) & 0xFF;
                sg += (c >> 8) & 0xFF;
                sb += c & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                dst[y * w + x] = ((sa / count) << 24) | ((sr / count) << 16)
                        | ((sg / count) << 8) | (sb / count);
                int top = y - r;
                if (top < 0) top = 0;
                int bottom = y + r + 1;
                if (bottom > h - 1) bottom = h - 1;
                int ct = src[top * w + x];
                int cb = src[bottom * w + x];
                sa += ((cb >>> 24) & 0xFF) - ((ct >>> 24) & 0xFF);
                sr += ((cb >> 16) & 0xFF) - ((ct >> 16) & 0xFF);
                sg += ((cb >> 8) & 0xFF) - ((ct >> 8) & 0xFF);
                sb += (cb & 0xFF) - (ct & 0xFF);
            }
        }
    }

    private static ColorMatrix grayscaleMatrix() {
        ColorMatrix m = new ColorMatrix();
        m.setSaturation(0f);
        return m;
    }

    static Path shapePath(RectF rect, Models.MaskShape shape) {
        Path path = new Path();
        if (shape == Models.MaskShape.OVAL) {
            path.addOval(rect, Path.Direction.CW);
        } else {
            path.addRect(rect, Path.Direction.CW);
        }
        return path;
    }

    static RectF toPixelRect(NfRect r, int w, int h) {
        return new RectF(r.l * w, r.t * h, r.r * w, r.b * h);
    }

    private static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : Math.min(v, hi);
    }
}
