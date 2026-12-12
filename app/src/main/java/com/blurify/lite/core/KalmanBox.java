package com.blurify.lite.core;

/**
 * Constant-velocity Kalman filter over a bounding box. The traced app ships
 * a kalman_box_tracker.dart; this is an independent implementation of the
 * same idea: four independent 2-state (value, velocity) filters for
 * center-x, center-y, width, height. Smoothing kills per-frame detector
 * jitter so boxes do not vibrate in the preview or the export.
 */
public final class KalmanBox {
    private static final class Axis {
        double x;      // estimate
        double v;      // velocity per second
        double p00 = 1.0, p01 = 0.0, p11 = 1.0;
        final double q; // process noise
        final double r; // measurement noise
        Axis(double q, double r) { this.q = q; this.r = r; }
    }

    private final Axis ax = new Axis(0.02, 0.01);
    private final Axis ay = new Axis(0.02, 0.01);
    private final Axis aw = new Axis(0.02, 0.01);
    private final Axis ah = new Axis(0.02, 0.01);
    private long lastMs = -1;
    private boolean init = false;

    public KalmanBox() {}

    public KalmanBox(NfRect first) { reset(first, 0L); }

    public void reset(NfRect rect, long tMs) {
        set(ax, rect.cx()); set(ay, rect.cy()); set(aw, rect.w()); set(ah, rect.h());
        lastMs = tMs;
        init = true;
    }

    private static void set(Axis a, double val) {
        a.x = val; a.v = 0; a.p00 = 1; a.p01 = 0; a.p11 = 1;
    }

    /** Predict to tMs without a measurement. */
    public NfRect predict(long tMs) {
        double dt = dtSeconds(tMs);
        predictAxis(ax, dt); predictAxis(ay, dt);
        predictAxis(aw, dt); predictAxis(ah, dt);
        lastMs = tMs;
        return current();
    }

    /** Non-mutating prediction (for matching cost computation). */
    public NfRect predictedAt(long tMs) {
        double dt = dtSeconds(tMs);
        double cx = ax.x + ax.v * dt;
        double cy = ay.x + ay.v * dt;
        double w = Math.max(0.001, aw.x + aw.v * dt);
        double h = Math.max(0.001, ah.x + ah.v * dt);
        NfRect out = new NfRect((float) (cx - w * 0.5), (float) (cy - h * 0.5),
                (float) (cx + w * 0.5), (float) (cy + h * 0.5));
        out.clamp01();
        return out;
    }

    /** Predict + fuse a new measurement at tMs. */
    public NfRect update(NfRect meas, long tMs) {
        if (!init) { reset(meas, tMs); return current(); }
        double dt = dtSeconds(tMs);
        updateAxis(ax, meas.cx(), dt);
        updateAxis(ay, meas.cy(), dt);
        updateAxis(aw, meas.w(), dt);
        updateAxis(ah, meas.h(), dt);
        lastMs = tMs;
        return current();
    }

    public NfRect current() {
        double hw = Math.max(0.001, aw.x) * 0.5;
        double hh = Math.max(0.001, ah.x) * 0.5;
        NfRect out = new NfRect(
                (float) (ax.x - hw), (float) (ay.x - hh),
                (float) (ax.x + hw), (float) (ay.x + hh));
        out.clamp01();
        return out;
    }

    private double dtSeconds(long tMs) {
        if (lastMs < 0) return 0.033;
        double dt = (tMs - lastMs) / 1000.0;
        if (dt <= 0) dt = 0.001;
        if (dt > 2.0) dt = 2.0;
        return dt;
    }

    private static void predictAxis(Axis a, double dt) {
        a.x += a.v * dt;
        double p00 = a.p00 + 2 * dt * a.p01 + dt * dt * a.p11 + a.q * dt * dt;
        double p01 = a.p01 + dt * a.p11;
        double p11 = a.p11 + a.q * dt;
        a.p00 = p00; a.p01 = p01; a.p11 = p11;
    }

    private static void updateAxis(Axis a, double meas, double dt) {
        predictAxis(a, dt);
        double s = a.p00 + a.r;
        double k0 = a.p00 / s;
        double k1 = a.p01 / s;
        double err = meas - a.x;
        a.x += k0 * err;
        a.v += k1 * err;
        double p00 = (1 - k0) * a.p00;
        double p01 = (1 - k0) * a.p01;
        double p11 = a.p11 - k1 * a.p00;
        a.p00 = p00; a.p01 = p01; a.p11 = Math.max(p11, 1e-9);
    }
}
