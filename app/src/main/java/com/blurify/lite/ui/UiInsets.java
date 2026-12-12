package com.blurify.lite.ui;

import android.app.Activity;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;

/**
 * Edge-to-edge padding for targetSdk 35: on Android 15+ the system bars are
 * transparent and content is laid out behind them by default, which covered
 * our toolbars. Pad the content root by the system-bar insets so nothing
 * hides under the status/navigation bars. Only applied on API 35+
 * (Android 15, where edge-to-edge is enforced for targetSdk 35); older
 * platforms already fit content below the bars by default, so padding
 * there would double-apply.
 */
public final class UiInsets {
    private UiInsets() {}

    public static void apply(Activity activity) {
        if (Build.VERSION.SDK_INT < 35) return;
        View content = activity.findViewById(android.R.id.content);
        if (content == null) return;
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            WindowInsets.Type.systemBars();
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
            return insets;
        });
        content.requestApplyInsets();
    }
}
