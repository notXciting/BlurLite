package com.blurify.lite.core;

/** Rectangle in normalized (0..1) image coordinates. The original app stores
 *  face boxes this way (see core/coordinate_mapping.dart in the trace), which
 *  makes boxes resolution-independent between preview and full-res export. */
public final class NfRect {
    public float l, t, r, b;

    public NfRect() {}

    public NfRect(float l, float t, float r, float b) {
        this.l = l; this.t = t; this.r = r; this.b = b;
    }

    public NfRect(NfRect o) { this(o.l, o.t, o.r, o.b); }

    public float w() { return Math.max(0f, r - l); }
    public float h() { return Math.max(0f, b - t); }
    public float area() { return w() * h(); }
    public float cx() { return (l + r) * 0.5f; }
    public float cy() { return (t + b) * 0.5f; }
    public float aspect() { return h() > 0 ? w() / h() : 0f; }

    public boolean isValid() { return r > l && b > t && w() > 0.001f && h() > 0.001f; }

    public void clamp01() {
        l = clamp(l); r = clamp(r); t = clamp(t); b = clamp(b);
        if (r < l) r = l;
        if (b < t) b = t;
    }

    static float clamp(float v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    /** Expand by a fraction of the box size (e.g. 0.08 = 8% each side). */
    public NfRect expanded(float frac) {
        float mx = w() * frac, my = h() * frac;
        NfRect out = new NfRect(l - mx, t - my, r + mx, b + my);
        out.clamp01();
        return out;
    }

    /** Scale around the center (track scale slider in the original editor). */
    public NfRect scaled(float s) {
        float cx = cx(), cy = cy(), hw = w() * 0.5f * s, hh = h() * 0.5f * s;
        NfRect out = new NfRect(cx - hw, cy - hh, cx + hw, cy + hh);
        out.clamp01();
        return out;
    }

    public NfRect translated(float dx, float dy) {
        NfRect out = new NfRect(l + dx, t + dy, r + dx, b + dy);
        // Keep inside the frame while preserving size where possible.
        if (out.l < 0) { out.r -= out.l; out.l = 0; }
        if (out.t < 0) { out.b -= out.t; out.t = 0; }
        if (out.r > 1) { out.l -= (out.r - 1); out.r = 1; }
        if (out.b > 1) { out.t -= (out.b - 1); out.b = 1; }
        out.clamp01();
        return out;
    }

    public float iou(NfRect o) {
        float il = Math.max(l, o.l), it = Math.max(t, o.t);
        float ir = Math.min(r, o.r), ib = Math.min(b, o.b);
        float iw = ir - il, ih = ib - it;
        if (iw <= 0 || ih <= 0) return 0f;
        float inter = iw * ih;
        float uni = area() + o.area() - inter;
        return uni > 0 ? inter / uni : 0f;
    }

    public boolean contains(float x, float y) {
        return x >= l && x <= r && y >= t && y <= b;
    }

    public static NfRect lerp(NfRect a, NfRect b, float f) {
        return new NfRect(
                a.l + (b.l - a.l) * f,
                a.t + (b.t - a.t) * f,
                a.r + (b.r - a.r) * f,
                a.b + (b.b - a.b) * f);
    }

    @Override public String toString() {
        return String.format(java.util.Locale.US, "[%.3f,%.3f,%.3f,%.3f]", l, t, r, b);
    }
}
