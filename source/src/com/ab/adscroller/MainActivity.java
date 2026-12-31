package com.ab.adscroller;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

public class MainActivity extends Activity {
    private TextView statusText;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        l.setPadding(pad, pad, pad, pad);

        statusText = new TextView(this);
        statusText.setTextSize(15);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(0, 0, 0, pad / 2);

        TextView t = new TextView(this);
        t.setText("Turn on Ad Scroller in Accessibility settings, then open Instagram.\n\nTurn it off there to stop.");
        t.setTextSize(17);
        t.setGravity(Gravity.CENTER);

        Button btn = new Button(this);
        btn.setText("Open Accessibility settings");
        btn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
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

        l.addView(statusText);
        l.addView(t);
        l.addView(btn);
        l.addView(alignSwitch, new LinearLayout.LayoutParams(-1, -2));
        l.addView(label);
        l.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        setContentView(l);
        updateStatus();
    }

    @Override protected void onResume() {
        super.onResume();
        updateStatus();
    }

    private void updateStatus() {
        if (statusText == null) return;
        String enabled = Settings.Secure.getString(
            getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean on = enabled != null && enabled.contains(getPackageName() + "/");
        statusText.setText(on ? "Service status: ON" : "Service status: OFF");
    }
}
