package com.blurify.lite.storage;

import android.content.Context;
import android.content.SharedPreferences;

import com.blurify.lite.core.Models;

/** Tiny flag store (original: onboarding_seen_v1, has_seen_editor_tour,
 *  has_seen_face_selection_hint, has_seen_projects_hint,
 *  review_successful_exports_v1, last_problem_report_at). */
public final class Prefs {
    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        sp = ctx.getSharedPreferences("blurify_prefs", Context.MODE_PRIVATE);
    }

    public boolean onboardingSeen() { return sp.getBoolean("onboarding_seen_v1", false); }
    public void setOnboardingSeen() { sp.edit().putBoolean("onboarding_seen_v1", true).apply(); }

    public boolean seen(String key) { return sp.getBoolean(key, false); }
    public void markSeen(String key) { sp.edit().putBoolean(key, true).apply(); }

    /** Remember the editor's current style settings so the next imported
     *  photo/video starts with them (no re-adjusting every time). */
    public void saveStyleDefaults(Models.Project p) {
        sp.edit()
                .putString("def_effect", p.effectStyle.name())
                .putString("def_shape", p.maskShape.name())
                .putFloat("def_intensity", p.intensity)
                .putFloat("def_faceScale", p.faceScale)
                .putInt("def_color", p.solidColor)
                .putString("def_emoji", p.emoji)
                .putBoolean("def_keepSharp", p.keepSelectedSharp)
                .apply();
    }

    /** Apply the remembered style settings to a freshly created project. */
    public void applyStyleDefaults(Models.Project p) {
        p.effectStyle = enumOr(Models.EffectStyle.class,
                sp.getString("def_effect", p.effectStyle.name()), p.effectStyle);
        p.maskShape = enumOr(Models.MaskShape.class,
                sp.getString("def_shape", p.maskShape.name()), p.maskShape);
        p.intensity = sp.getFloat("def_intensity", p.intensity);
        p.faceScale = sp.getFloat("def_faceScale", p.faceScale);
        p.solidColor = sp.getInt("def_color", p.solidColor);
        String emoji = sp.getString("def_emoji", null);
        if (emoji != null && !emoji.isEmpty()) p.emoji = emoji;
        p.keepSelectedSharp = sp.getBoolean("def_keepSharp", p.keepSelectedSharp);
    }

    private static <E extends Enum<E>> E enumOr(Class<E> cls, String name, E fallback) {
        try { return Enum.valueOf(cls, name); } catch (Exception e) { return fallback; }
    }

    public int successfulExports() { return sp.getInt("successful_exports_v1", 0); }
    public void incSuccessfulExports() {
        sp.edit().putInt("successful_exports_v1", successfulExports() + 1).apply();
    }

    /** Device fingerprint used as the copyable Support ID (original support
     *  screen shows a Support ID + Copy button). No account, no server. */
    public String supportId() {
        String base = android.os.Build.MANUFACTURER + "|" + android.os.Build.MODEL + "|"
                + android.os.Build.VERSION.RELEASE + "|"
                + sp.getString("device_seed", "");
        if (sp.getString("device_seed", "").isEmpty()) {
            String seed = java.util.UUID.randomUUID().toString();
            sp.edit().putString("device_seed", seed).apply();
            base = android.os.Build.MANUFACTURER + "|" + android.os.Build.MODEL
                    + "|" + android.os.Build.VERSION.RELEASE + "|" + seed;
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(base.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("BL-");
            for (int i = 0; i < 4; i++) sb.append(String.format("%02X", h[i]));
            return sb.toString();
        } catch (Exception e) {
            return "BL-UNKNOWN";
        }
    }
}
