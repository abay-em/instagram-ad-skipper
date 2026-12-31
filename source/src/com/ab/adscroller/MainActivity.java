package com.ab.adscroller;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.URLSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {
    private static final String DEV_EMAIL = "abay@aster.cx";
    private static final String REPO_URL = "https://github.com/abay-em/instagram-ad-skipper";

    private TextView statusText;
    private Button turnOffBtn;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (24 * d);

        FrameLayout root = new FrameLayout(this);
        root.setFitsSystemWindows(true);

        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        l.setPadding(pad, pad, pad, pad);

        statusText = new TextView(this);
        statusText.setTextSize(15);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(0, 0, 0, pad / 2);

        TextView t = new TextView(this);
        t.setText("Turn on Ad Scroller in Accessibility settings, then open Instagram.\n\nUse the button below to turn it off anytime.");
        t.setTextSize(17);
        t.setGravity(Gravity.CENTER);

        Button btn = new Button(this);
        btn.setText("Open Accessibility settings");
        btn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        });

        turnOffBtn = new Button(this);
        turnOffBtn.setText("Turn off Ad Scroller");
        turnOffBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (AdService.disableService()) {
                    Toast.makeText(MainActivity.this, "Ad Scroller turned off", Toast.LENGTH_SHORT).show();
                    turnOffBtn.postDelayed(new Runnable() {
                        @Override public void run() {
                            updateStatus();
                        }
                    }, 250);
                } else {
                    Toast.makeText(MainActivity.this, "Service is not active", Toast.LENGTH_SHORT).show();
                    updateStatus();
                }
            }
        });

        final SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);

        Switch alignSwitch = new Switch(this);
        alignSwitch.setText("Auto-align next post");
        alignSwitch.setTextSize(16);
        alignSwitch.setPadding(0, pad, 0, pad / 3);
        alignSwitch.setChecked(prefs.getBoolean("auto_align", true));
        alignSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                prefs.edit().putBoolean("auto_align", isChecked).apply();
            }
        });

        final TextView label = new TextView(this);
        label.setPadding(0, pad / 2, 0, 0);
        label.setGravity(Gravity.CENTER);

        SeekBar bar = new SeekBar(this);
        bar.setMax(50); // 20% to 70% of screen height
        int saved = prefs.getInt("length", 50);
        bar.setProgress(saved - 20);
        label.setText("Fallback post scroll length: " + saved + "%");
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean user) {
                prefs.edit().putInt("length", v + 20).apply();
                label.setText("Fallback post scroll length: " + (v + 20) + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(-2, -2);
        btnParams.topMargin = Math.round(12 * d);

        l.addView(statusText);
        l.addView(t);
        l.addView(btn, btnParams);
        LinearLayout.LayoutParams offParams = new LinearLayout.LayoutParams(-2, -2);
        offParams.topMargin = Math.round(8 * d);
        l.addView(turnOffBtn, offParams);
        l.addView(alignSwitch, new LinearLayout.LayoutParams(-1, -2));
        l.addView(label);
        l.addView(bar, new LinearLayout.LayoutParams(-1, -2));

        // Top-right crisp vector info button with borderless ripple
        ImageButton infoBtn = new ImageButton(this);
        infoBtn.setImageResource(R.drawable.ic_info);
        infoBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        infoBtn.setContentDescription("About Ad Scroller");
        int iconPad = Math.round(10 * d);
        infoBtn.setPadding(iconPad, iconPad, iconPad, iconPad);

        TypedValue outValue = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true);
        infoBtn.setBackgroundResource(outValue.resourceId);

        TypedValue textAttr = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.textColorSecondary, textAttr, true)) {
            if (textAttr.type >= TypedValue.TYPE_FIRST_COLOR_INT
                    && textAttr.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                infoBtn.setColorFilter(textAttr.data);
            }
        }

        infoBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showInfoDialog();
            }
        });

        int size = Math.round(44 * d);
        int margin = Math.round(8 * d);
        FrameLayout.LayoutParams infoParams = new FrameLayout.LayoutParams(size, size, Gravity.TOP | Gravity.END);
        infoParams.setMargins(margin, margin, margin, margin);

        root.addView(l, new FrameLayout.LayoutParams(-1, -1));
        root.addView(infoBtn, infoParams);
        setContentView(root);
        updateStatus();
    }

    @Override protected void onResume() {
        super.onResume();
        updateStatus();
    }

    private void showInfoDialog() {
        String version = getAppVersion();
        float d = getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * d);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, Math.round(12 * d), pad, Math.round(4 * d));

        TextView ver = new TextView(this);
        ver.setText("Version: " + version);
        ver.setTextSize(15);
        ver.setPadding(0, 0, 0, Math.round(10 * d));

        TextView dev = new TextView(this);
        dev.setText("Developer: Abay");
        dev.setTextSize(15);
        dev.setPadding(0, 0, 0, Math.round(6 * d));

        TextView email = new TextView(this);
        String emailLabel = "Email: ";
        SpannableString emailSpan = new SpannableString(emailLabel + DEV_EMAIL);
        emailSpan.setSpan(new URLSpan("mailto:" + DEV_EMAIL), emailLabel.length(),
            emailSpan.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        email.setText(emailSpan);
        email.setTextSize(15);
        email.setMovementMethod(LinkMovementMethod.getInstance());
        email.setPadding(0, 0, 0, Math.round(6 * d));

        TextView github = new TextView(this);
        String ghLabel = "GitHub: ";
        String ghText = "abay-em/instagram-ad-skipper";
        SpannableString ghSpan = new SpannableString(ghLabel + ghText);
        ghSpan.setSpan(new URLSpan(REPO_URL), ghLabel.length(),
            ghSpan.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        github.setText(ghSpan);
        github.setTextSize(15);
        github.setMovementMethod(LinkMovementMethod.getInstance());
        github.setPadding(0, 0, 0, Math.round(8 * d));

        content.addView(ver);
        content.addView(dev);
        content.addView(email);
        content.addView(github);

        new AlertDialog.Builder(this)
            .setTitle("Ad Scroller")
            .setView(content)
            .setPositiveButton("Close", null)
            .show();
    }

    private String getAppVersion() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= 28) {
                return info.versionName + " (" + info.getLongVersionCode() + ")";
            }
            return info.versionName;
        } catch (Exception e) {
            return "1.3.3";
        }
    }

    private void updateStatus() {
        if (statusText == null) return;
        String enabled = Settings.Secure.getString(
            getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean on = enabled != null && enabled.contains(getPackageName() + "/");
        statusText.setText(on ? "Service status: ON" : "Service status: OFF");
        if (turnOffBtn != null) {
            turnOffBtn.setVisibility(on ? View.VISIBLE : View.GONE);
        }
    }
}
