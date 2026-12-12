package com.blurify.lite.ui;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import com.blurify.lite.media.ImportHelper;
import com.blurify.lite.storage.ProjectStore;

import java.util.ArrayList;
import java.util.List;

/** Receives media shared from other apps (original: ShareActivity with
 *  SEND / SEND_MULTIPLE for image/* and video/*). Creates a project and
 *  opens the editor. */
public class ShareActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        List<Uri> uris = extractUris(getIntent());
        if (uris.isEmpty()) {
            Toast.makeText(this, "No photo or video was shared.", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        Toast.makeText(this, "Importing shared media…", Toast.LENGTH_SHORT).show();
        ProjectStore store = new ProjectStore(this);
        new Thread(() -> {
            try {
                ImportHelper.Result imported = ImportHelper.importUris(this, store, uris);
                runOnUiThread(() -> {
                    Intent i = new Intent(ShareActivity.this, EditorActivity.class);
                    i.putExtra("projectId", imported.project.id);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    startActivity(i);
                    finish();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    Toast.makeText(this, "This file couldn't be opened. Please pick another video or photo.",
                            Toast.LENGTH_LONG).show();
                    finish();
                });
            }
        }).start();
    }

    private List<Uri> extractUris(Intent intent) {
        List<Uri> out = new ArrayList<>();
        if (intent == null) return out;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) out.add(uri);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) out.addAll(list);
        }
        return out;
    }
}
