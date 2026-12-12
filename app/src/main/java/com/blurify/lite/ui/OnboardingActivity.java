package com.blurify.lite.ui;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.blurify.lite.R;
import com.blurify.lite.storage.Prefs;

/** First-run pages, mirroring the traced onboarding flow:
 *  welcome/privacy -> choose photo or video -> styles -> privacy/terms accept. */
public class OnboardingActivity extends Activity {
    private static final String[][] PAGES = {
            {"Welcome to BlurLite",
                    "Private, on-device blurring of faces and license plates for your photos and videos. Let's get started.\n\n"
                            + "BlurLite finds and blurs faces and license plates entirely on your phone. No media ever leaves your device.\n\n"
                            + "Because all face scanning and exporting runs locally, the processing speed may vary depending on your device's hardware capabilities."},
            {"Pick a photo or a video",
                    "Choose one video (up to 10 minutes) or several photos at once. They open together and you decide what to blur in each one.\n\n"
                            + "Your original in the gallery stays untouched — BlurLite works on its own copy."},
            {"Hide them your way",
                    "All styles for hiding: blur, pixelate, black & white, solid color, or emoji.\n\n"
                            + "Change the blur style (mosaic, solid color, etc.), shape, and intensity from the style panel. Double-tap a colored box to give just that one its own color; double-tap an emoji box to give just that one its own emoji."},
            {"Your privacy is our priority",
                    "The media you select remains completely on your device and is NEVER uploaded to any server.\n\n"
                            + "Which features you use stays on your device too. BlurLite has no ads and no trackers."},
    };

    private int page = 0;
    private TextView tvTitle, tvBody, tvLinks;
    private Button btnNext, btnSkip;
    private View agreeRow;
    private CheckBox cbAgree;
    private Prefs prefs;
    private ScrollView onboardScroll;
    private final View[] dots = new View[4];

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        setContentView(R.layout.activity_onboarding);
        UiInsets.apply(this);
        tvTitle = findViewById(R.id.tvTitle);
        tvBody = findViewById(R.id.tvBody);
        tvLinks = findViewById(R.id.tvLinks);
        btnNext = findViewById(R.id.btnNext);
        btnSkip = findViewById(R.id.btnSkip);
        agreeRow = findViewById(R.id.agreeRow);
        cbAgree = findViewById(R.id.cbAgree);
        onboardScroll = findViewById(R.id.onboardScroll);
        dots[0] = findViewById(R.id.dot0);
        dots[1] = findViewById(R.id.dot1);
        dots[2] = findViewById(R.id.dot2);
        dots[3] = findViewById(R.id.dot3);
        ImageView mark = findViewById(R.id.ivOnboardMark);
        if (mark != null) mark.setColorFilter(getResources().getColor(R.color.primary, getTheme()));
        TextView tvAgree = findViewById(R.id.tvAgree);
        tvAgree.setText("I agree to the Terms of Use and Privacy Policy");
        // Links row on the last page.
        SpannableString links = new SpannableString("Privacy Policy    ·    Terms of Use");
        links.setSpan(new ClickableSpan() {
            @Override public void onClick(View w) { openLegal("privacy", "Privacy Policy"); }
        }, 0, "Privacy Policy".length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        links.setSpan(new ClickableSpan() {
            @Override public void onClick(View w) { openLegal("terms", "Terms of Use"); }
        }, links.length() - "Terms of Use".length(), links.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        tvLinks.setText(links);
        tvLinks.setMovementMethod(LinkMovementMethod.getInstance());

        btnNext.setOnClickListener(v -> onNext());
        btnSkip.setOnClickListener(v -> finishOnboarding());
        showPage(0);
    }

    private void showPage(int i) {
        page = i;
        tvTitle.setText(PAGES[i][0]);
        tvBody.setText(PAGES[i][1]);
        boolean last = i == PAGES.length - 1;
        agreeRow.setVisibility(last ? View.VISIBLE : View.GONE);
        tvLinks.setVisibility(last ? View.VISIBLE : View.GONE);
        btnNext.setText(last ? "Get started" : "Continue");
        btnSkip.setText(last ? "Not now" : "Skip");
        updateDots();
        if (onboardScroll != null) onboardScroll.scrollTo(0, 0);
        // Small, calm transition between pages.
        tvTitle.setAlpha(0f);
        tvBody.setAlpha(0f);
        tvTitle.animate().alpha(1f).setDuration(180).start();
        tvBody.animate().alpha(1f).setDuration(220).start();
    }

    private void updateDots() {
        for (int i = 0; i < dots.length; i++) {
            View dot = dots[i];
            if (dot == null) continue;
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) dot.getLayoutParams();
            lp.width = dp(i == page ? 20 : 8);
            dot.setLayoutParams(lp);
            dot.setBackgroundResource(i == page ? R.drawable.bg_dot_active : R.drawable.bg_dot_inactive);
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void onNext() {
        if (page < PAGES.length - 1) {
            showPage(page + 1);
        } else {
            if (!cbAgree.isChecked()) {
                Toast.makeText(this, "Please accept to continue.", Toast.LENGTH_LONG).show();
                return;
            }
            finishOnboarding();
        }
    }

    private void finishOnboarding() {
        prefs.setOnboardingSeen();
        finish();
    }

    private void openLegal(String doc, String title) {
        Intent i = new Intent(this, LegalActivity.class);
        i.putExtra("doc", doc);
        i.putExtra("title", title);
        startActivity(i);
    }

    @Override
    public void onBackPressed() {
        if (page > 0) showPage(page - 1);
        else finishOnboarding();
    }
}
