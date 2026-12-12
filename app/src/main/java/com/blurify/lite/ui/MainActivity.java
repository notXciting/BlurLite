package com.blurify.lite.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.blurify.lite.R;
import com.blurify.lite.core.Models;
import com.blurify.lite.media.ImportHelper;
import com.blurify.lite.storage.Prefs;
import com.blurify.lite.storage.ProjectStore;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_PHOTOS = 101;
    private static final int REQ_VIDEO = 102;

    private ProjectStore store;
    private Prefs prefs;
    private LinearLayout projectsContainer;
    private TextView tvHint, tvProjectCount;
    private View tipChip;
    private View emptyState;
    private List<Uri> pendingDuplicateUris;
    private ImportHelper.Result pendingResult;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new ProjectStore(this);
        prefs = new Prefs(this);
        if (!prefs.onboardingSeen()) {
            startActivity(new Intent(this, OnboardingActivity.class));
            // fall through: home is behind onboarding
        }
        setContentView(R.layout.activity_main);
        UiInsets.apply(this);
        projectsContainer = findViewById(R.id.projectsContainer);
        tvHint = findViewById(R.id.tvHint);
        tvProjectCount = findViewById(R.id.tvProjectCount);
        tipChip = findViewById(R.id.tipChip);
        emptyState = findViewById(R.id.emptyState);
        // Icon tints in code (framework ImageView android:tint is unreliable
        // in apps that also carry AppCompat resources transitively).
        ImageView ivHeader = findViewById(R.id.ivShieldHeader);
        if (ivHeader != null) ivHeader.setColorFilter(col(R.color.primary));
        ImageView ivEmpty = findViewById(R.id.ivEmptyShield);
        if (ivEmpty != null) ivEmpty.setColorFilter(col(R.color.outline));
        ImageView ivPhotoIcon = findViewById(R.id.ivPhotoIcon);
        if (ivPhotoIcon != null) ivPhotoIcon.setColorFilter(col(R.color.primary));
        ImageView ivVideoIcon = findViewById(R.id.ivVideoIcon);
        if (ivVideoIcon != null) ivVideoIcon.setColorFilter(col(R.color.primary));
        ImageView ivInfo = findViewById(R.id.ivTipInfo);
        if (ivInfo != null) ivInfo.setColorFilter(col(R.color.on_primary_container));
        ImageView btnTipClose = findViewById(R.id.btnTipClose);
        if (btnTipClose != null) {
            btnTipClose.setColorFilter(col(R.color.on_primary_container));
            btnTipClose.setOnClickListener(v -> dismissTip());
        }
        if (tipChip != null) {
            if (!prefs.seen("has_seen_projects_hint")) {
                tipChip.setVisibility(View.VISIBLE);
            }
            tipChip.setOnClickListener(v -> dismissTip());
        }
        findViewById(R.id.btnSelectPhotos).setOnClickListener(v -> pickPhotos());
        findViewById(R.id.btnSelectVideo).setOnClickListener(v -> pickVideo());
        findViewById(R.id.btnPrivacy).setOnClickListener(v ->
                openLegal("privacy", getString(R.string.privacy_policy)));
        findViewById(R.id.btnTerms).setOnClickListener(v ->
                openLegal("terms", getString(R.string.terms_of_use)));
        findViewById(R.id.btnAbout).setOnClickListener(v ->
                startActivity(new Intent(this, AboutActivity.class)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshProjects();
    }

    private void openLegal(String doc, String title) {
        Intent i = new Intent(this, LegalActivity.class);
        i.putExtra("doc", doc);
        i.putExtra("title", title);
        startActivity(i);
    }

    private void pickPhotos() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.setType("image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_PHOTOS);
    }

    private void pickVideo() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.setType("video/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_VIDEO);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                uris.add(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        for (Uri u : uris) {
            try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch (Exception ignored) {}
        }
        importInBackground(uris);
    }

    private void importInBackground(List<Uri> uris) {
        android.app.ProgressDialog dialog = new android.app.ProgressDialog(this);
        dialog.setMessage("Importing… Your original stays in your gallery.");
        dialog.setCancelable(false);
        dialog.show();
        new Thread(() -> {
            try {
                ImportHelper.Result imported = ImportHelper.importUris(this, store, uris);
                String duplicateId = ImportHelper.findDuplicate(store, imported.fingerprint);
                // findDuplicate will match the just-imported project; compare
                // against others by checking the saved id differs.
                if (duplicateId != null && duplicateId.equals(imported.project.id)) {
                    // Re-scan excluding self.
                    duplicateId = null;
                    for (ProjectStore.Summary s : store.list()) {
                        if (s.id.equals(imported.project.id)) continue;
                        if (s.dir != null) {
                            java.io.File fp = new java.io.File(s.dir, "fingerprint.txt");
                            if (fp.exists()) {
                                String saved = new String(java.nio.file.Files.readAllBytes(fp.toPath()),
                                        java.nio.charset.StandardCharsets.UTF_8).trim();
                                if (saved.equals(imported.fingerprint)) duplicateId = s.id;
                            }
                        }
                    }
                }
                final String dup = duplicateId;
                runOnUiThread(() -> {
                    dialog.dismiss();
                    if (imported.videoTooLong) {
                        Toast.makeText(this, "Videos must be 10 minutes or shorter. Imported anyway — scanning may be slow.",
                                Toast.LENGTH_LONG).show();
                    }
                    if (dup != null) {
                        pendingResult = imported;
                        new AlertDialog.Builder(this)
                                .setTitle("You already have a project for this")
                                .setMessage("Its scan, your edits and its copy of the media are removed from this device. The original in your gallery is untouched.\n\nContinue where you left off in the existing project?")
                                .setPositiveButton("Open existing", (d, w) -> {
                                    store.delete(imported.project.id);
                                    openEditor(dup);
                                })
                                .setNegativeButton("Import as new", (d, w) -> openEditor(imported.project.id))
                                .setNeutralButton("Cancel", (d, w) -> store.delete(imported.project.id))
                                .show();
                    } else {
                        openEditor(imported.project.id);
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    dialog.dismiss();
                    Toast.makeText(this, "This file couldn't be opened. Please pick another video or photo.",
                            Toast.LENGTH_LONG).show();
                });
            }
        }).start();
    }

    private void dismissTip() {
        if (tipChip != null) tipChip.setVisibility(View.GONE);
        prefs.markSeen("has_seen_projects_hint");
    }

    private int col(int resId) {
        return getResources().getColor(resId, getTheme());
    }

    private void openEditor(String projectId) {
        Intent i = new Intent(this, EditorActivity.class);
        i.putExtra("projectId", projectId);
        startActivity(i);
    }

    private void refreshProjects() {
        try {
            refreshProjectsInternal();
        } catch (Throwable t) {
            // Never let a home-screen refresh take the whole app down.
            android.util.Log.e("BlurLiteHome", "refreshProjects failed", t);
            if (emptyState != null) emptyState.setVisibility(View.VISIBLE);
            if (tvProjectCount != null) tvProjectCount.setVisibility(View.GONE);
        }
    }

    private void refreshProjectsInternal() {
        if (projectsContainer == null) return;
        projectsContainer.removeAllViews();
        List<ProjectStore.Summary> projects;
        try {
            projects = store.list();
        } catch (Exception e) {
            projects = new ArrayList<>();
        }
        if (projects.isEmpty()) {
            if (emptyState != null) emptyState.setVisibility(View.VISIBLE);
            if (tvProjectCount != null) tvProjectCount.setVisibility(View.GONE);
            return;
        }
        if (emptyState != null) emptyState.setVisibility(View.GONE);
        if (tvProjectCount != null) {
            tvProjectCount.setText(String.valueOf(projects.size()));
            tvProjectCount.setVisibility(View.VISIBLE);
        }
        for (ProjectStore.Summary s : projects) {
            try {
                projectsContainer.addView(projectRow(s));
            } catch (Throwable t) {
                android.util.Log.e("BlurLiteHome", "Failed to build project row " + s.id, t);
            }
        }
    }

    private View projectRow(ProjectStore.Summary s) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(10), dp(10), dp(6), dp(10));
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setClickable(true);
        row.setFocusable(true);

        GradientDrawable content = new GradientDrawable();
        content.setColor(col(R.color.surface));
        content.setCornerRadius(dp(16));
        content.setStroke(dp(1), col(R.color.outline_variant));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(dp(16));
        row.setBackground(new RippleDrawable(
                ColorStateList.valueOf(col(R.color.ripple)), content, mask));
        row.setClipToOutline(true);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        row.setLayoutParams(lp);

        ImageView thumb = new ImageView(this);
        thumb.setLayoutParams(new LinearLayout.LayoutParams(dp(64), dp(64)));
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable tbg = new GradientDrawable();
        tbg.setColor(col(R.color.surface_variant));
        tbg.setCornerRadius(dp(12));
        thumb.setBackground(tbg);
        thumb.setClipToOutline(true);
        if (s.poster != null && s.poster.exists()) {
            Bitmap bmp = decodeThumbnail(s.poster, dp(64));
            if (bmp != null) thumb.setImageBitmap(bmp);
        }
        row.addView(thumb);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tp.leftMargin = dp(12);
        tp.rightMargin = dp(4);
        texts.setLayoutParams(tp);

        TextView name = new TextView(this);
        name.setText(s.name);
        name.setTextSize(16);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        name.setTextColor(col(R.color.on_surface));
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(name);

        TextView meta = new TextView(this);
        meta.setText((s.isVideo ? "Video" : (s.mediaCount > 1 ? s.mediaCount + " photos" : "Photo"))
                + " · " + friendlyDate(s.updatedAtMs));
        meta.setTextSize(13);
        meta.setTextColor(col(R.color.on_surface_variant));
        meta.setMaxLines(1);
        meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(meta);
        row.addView(texts);

        ImageButton more = new ImageButton(this);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(dp(48), dp(48));
        more.setLayoutParams(mp);
        GradientDrawable moreMask = new GradientDrawable();
        moreMask.setShape(GradientDrawable.OVAL);
        moreMask.setColor(Color.WHITE);
        more.setBackground(new RippleDrawable(
                ColorStateList.valueOf(col(R.color.ripple)), null, moreMask));
        more.setImageResource(R.drawable.ic_more_vert);
        more.setColorFilter(col(R.color.on_surface_variant));
        more.setContentDescription("Project options");
        more.setOnClickListener(v -> showProjectMenu(s));
        row.addView(more);

        row.setOnClickListener(v -> openEditor(s.id));
        return row;
    }

    /** Decode only as many pixels as the card needs, keeping Home light. */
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

    /** Friendly, localized-feeling timestamp for project cards. */
    private String friendlyDate(long ms) {
        long now = System.currentTimeMillis();
        long diff = Math.max(0, now - ms);
        if (diff < 60_000L) return "just now";
        if (diff < 3_600_000L) {
            long mins = diff / 60_000L;
            return mins + (mins == 1 ? " min ago" : " mins ago");
        }
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(ms);
        Calendar today = Calendar.getInstance();
        if (then.get(Calendar.YEAR) == today.get(Calendar.YEAR)
                && then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)) {
            return "today, " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(ms));
        }
        today.add(Calendar.DAY_OF_YEAR, -1);
        if (then.get(Calendar.YEAR) == today.get(Calendar.YEAR)
                && then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)) {
            return "yesterday, " + new SimpleDateFormat("HH:mm", Locale.US).format(new Date(ms));
        }
        return new SimpleDateFormat("d MMM yyyy", Locale.US).format(new Date(ms));
    }

    private void showProjectMenu(ProjectStore.Summary s) {
        String[] actions = {"Rename", "Start over (rescan)", "Delete project"};
        new AlertDialog.Builder(this)
                .setTitle(s.name)
                .setItems(actions, (d, which) -> {
                    if (which == 0) renameProject(s);
                    else if (which == 1) startOver(s);
                    else confirmDelete(s);
                })
                .show();
    }

    private void renameProject(ProjectStore.Summary s) {
        EditText input = new EditText(this);
        input.setText(s.name);
        input.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("Project name")
                .setView(input)
                .setPositiveButton("Save", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) return;
                    new Thread(() -> {
                        try {
                            Models.Project p = store.load(s.id);
                            p.name = name;
                            store.save(p);
                        } catch (Exception ignored) {}
                        runOnUiThread(this::refreshProjects);
                    }).start();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void startOver(ProjectStore.Summary s) {
        new AlertDialog.Builder(this)
                .setTitle("Start over?")
                .setMessage("This clears the scan and edits in \"" + s.name + "\" and lets you rescan. The media copy stays.")
                .setPositiveButton("Start over", (d, w) -> {
                    new Thread(() -> {
                        try {
                            Models.Project p = store.load(s.id);
                            p.tracks.clear();
                            p.suppressedTrackIds.clear();
                            p.revealStrokes.clear();
                            p.paintStrokes.clear();
                            p.trackColors.clear();
                            p.trackEmojis.clear();
                            p.trackScales.clear();
                            File dir = store.dir(p.id);
                            File[] files = dir.listFiles((f, n) -> n.startsWith("mask_"));
                            if (files != null) {
                                for (File f : files) {
                                    //noinspection ResultOfMethodCallIgnored
                                    f.delete();
                                }
                            }
                            store.save(p);
                        } catch (Exception ignored) {}
                        runOnUiThread(() -> {
                            refreshProjects();
                            openEditor(s.id);
                        });
                    }).start();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDelete(ProjectStore.Summary s) {
        new AlertDialog.Builder(this)
                .setTitle("Delete this project?")
                .setMessage("Its scan, your edits and its copy of the media (" + s.name
                        + ") are removed from this device. The original in your gallery is untouched.")
                .setPositiveButton("Delete", (d, w) -> {
                    store.delete(s.id);
                    refreshProjects();
                    Toast.makeText(this, "Project deleted.", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
