package com.blurify.lite.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import com.blurify.lite.R;
import com.blurify.lite.storage.ProjectStore;

/**
 * About screen: what BlurLite is, who made it, and the local data controls.
 * Everything here is informational except "Delete all projects", which only
 * removes app-private project copies — gallery originals are never touched.
 */
public class AboutActivity extends Activity {
    private ProjectStore store;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_about);
        UiInsets.apply(this);
        store = new ProjectStore(this);

        ImageView back = findViewById(R.id.btnAboutBack);
        if (back != null) {
            back.setColorFilter(getResources().getColor(R.color.on_surface, getTheme()));
            back.setOnClickListener(v -> finish());
        }

        TextView version = findViewById(R.id.tvAboutVersion);
        if (version != null) version.setText("Version " + appVersion());

        // Icons are tinted here rather than with android:tint in the layout so
        // they follow the green token in both light and dark themes.
        int primary = getResources().getColor(R.color.primary, getTheme());
        tint(R.id.iconDetect, primary);
        tint(R.id.iconPrivate, primary);
        tint(R.id.iconControl, primary);
        tint(R.id.iconData, getResources().getColor(R.color.error, getTheme()));

        findViewById(R.id.btnDeleteAll).setOnClickListener(v -> confirmDeleteAll());
    }

    private void tint(int id, int color) {
        ImageView icon = findViewById(id);
        if (icon != null) icon.setColorFilter(color);
    }

    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "unknown";
        }
    }

    private void confirmDeleteAll() {
        new AlertDialog.Builder(this)
                .setTitle("Delete all projects?")
                .setMessage("Every project copy and edit stored by BlurLite on this device will be removed. "
                        + "Your gallery originals are untouched.")
                .setPositiveButton("Delete everything", (d, w) -> {
                    for (ProjectStore.Summary s : store.list()) {
                        store.delete(s.id);
                    }
                    Toast.makeText(this, "All projects deleted.", Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
