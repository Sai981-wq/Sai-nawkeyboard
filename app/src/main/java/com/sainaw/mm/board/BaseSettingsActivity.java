package com.sainaw.mm.board;

import android.content.SharedPreferences;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

public abstract class BaseSettingsActivity extends AppCompatActivity {
    protected SharedPreferences prefs;

    protected void initSettingsScreen(int layoutRes, int titleRes, boolean showUpButton) {
        initSettingsScreen(layoutRes, getString(titleRes), showUpButton);
    }

    protected void initSettingsScreen(int layoutRes, CharSequence title, boolean showUpButton) {
        setContentView(layoutRes);
        ActionBar bar = getSupportActionBar();
        if (bar != null) {
            bar.setTitle(title);
            bar.setDisplayHomeAsUpEnabled(showUpButton);
        }
        prefs = KeyboardUtils.getSafePrefs(this);
    }

    protected void setupSwitch(int viewId, String prefKey, boolean defaultValue) {
        SwitchCompat switchView = findViewById(viewId);
        if (switchView != null) {
            switchView.setChecked(prefs.getBoolean(prefKey, defaultValue));
            switchView.setOnCheckedChangeListener((buttonView, isChecked) ->
                    prefs.edit().putBoolean(prefKey, isChecked).apply());
        }
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }
}
