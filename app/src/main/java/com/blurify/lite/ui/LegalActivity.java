package com.blurify.lite.ui;

import android.app.Activity;
import android.os.Bundle;
import android.widget.ImageView;
import android.widget.TextView;

import com.blurify.lite.R;

public class LegalActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_legal);
        UiInsets.apply(this);
        ImageView back = findViewById(R.id.btnLegalBack);
        if (back != null) {
            back.setColorFilter(getResources().getColor(R.color.on_surface, getTheme()));
            back.setOnClickListener(v -> finish());
        }
        String doc = getIntent().getStringExtra("doc");
        String title = getIntent().getStringExtra("title");
        TextView tvTitle = findViewById(R.id.tvLegalTitle);
        TextView tvBody = findViewById(R.id.tvLegalBody);
        if (title != null) tvTitle.setText(title);
        int bodyRes;
        if ("terms".equals(doc)) {
            bodyRes = R.string.terms_body;
            if (title == null) tvTitle.setText(R.string.terms_of_use);
        } else if ("kvkk".equals(doc)) {
            bodyRes = R.string.kvkk_body;
            if (title == null) tvTitle.setText(R.string.delete_my_data);
        } else {
            bodyRes = R.string.privacy_body;
            if (title == null) tvTitle.setText(R.string.privacy_policy);
        }
        tvBody.setText(getString(bodyRes));
    }
}
