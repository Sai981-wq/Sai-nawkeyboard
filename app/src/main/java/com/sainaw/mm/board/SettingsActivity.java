package com.sainaw.mm.board;

import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.Toast;
import androidx.appcompat.app.AlertDialog;

public class SettingsActivity extends BaseSettingsActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSettingsScreen(R.layout.activity_settings, R.string.settings_name, false);

        setupButton(R.id.btn_enable_keyboard,
                v -> startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)));

        setupButton(R.id.btn_select_keyboard, v -> {
            InputMethodManager imeManager = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imeManager != null) imeManager.showInputMethodPicker();
            else Toast.makeText(this, R.string.error_toast, Toast.LENGTH_SHORT).show();
        });

        setupButton(R.id.btn_languages,
                v -> startActivity(new Intent(this, LanguageSettingsActivity.class)));
        setupSwitch(R.id.switch_myanmar_offline_enabled, "myanmar_offline_enabled", false);
        setupButton(R.id.btn_feedback,
                v -> startActivity(new Intent(this, FeedbackSettingsActivity.class)));
        setupButton(R.id.btn_accessibility,
                v -> startActivity(new Intent(this, AccessibilitySettingsActivity.class)));
        setupButton(R.id.btn_about, v -> showAboutDialog());

        setupSwitch(R.id.switch_theme, "dark_theme", false);
        setupSwitch(R.id.switch_number_row, "number_row", false);
        setupSwitch(R.id.switch_auto_caps, "auto_caps", true);
    }

    private void setupButton(int id, View.OnClickListener listener) {
        Button btn = findViewById(id);
        if (btn != null) btn.setOnClickListener(listener);
    }

    private void showAboutDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.about_title)
                .setMessage(R.string.about_message)
                .setPositiveButton(R.string.btn_ok, null)
                .show();
    }
}

