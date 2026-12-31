package com.sainaw.mm.board;

import android.os.Bundle;

public class LanguageSettingsActivity extends BaseSettingsActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSettingsScreen(R.layout.activity_language_settings, "Languages", true);

        setupSwitch(R.id.switch_mm, "enable_mm", true);
        setupSwitch(R.id.switch_shan, "enable_shan", true);
    }
}

