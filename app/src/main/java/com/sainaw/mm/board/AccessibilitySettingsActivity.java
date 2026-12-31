package com.sainaw.mm.board;

import android.os.Bundle;

public class AccessibilitySettingsActivity extends BaseSettingsActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSettingsScreen(R.layout.activity_accessibility_settings, "Accessibility", true);

        setupSwitch(R.id.switch_typing_mode, "lift_to_type", true);
        setupSwitch(R.id.switch_phonetic_sounds, "use_phonetic_sounds", true);
        setupSwitch(R.id.switch_shan_phonetic_sounds, "use_shan_phonetic_sounds", true);
        setupSwitch(R.id.switch_smart_echo, "smart_echo", false);
    }
}

