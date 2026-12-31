package com.sainaw.mm.board;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import java.io.File;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

public class FeedbackSettingsActivity extends BaseSettingsActivity {
    private static final String DEFAULT_PACK = "System Default";
    private static final String[] VIBRATE_OPTIONS = {"System Default", "Light", "Medium", "Strong"};
    private static final String[] SOUND_OPTIONS = {"Low", "Normal", "High"};

    private TextView tvVibrateStrengthVal;
    private TextView tvSoundVolumeVal;
    private TextView tvSoundPackVal;
    private AlertDialog packDialog;
    private String packToExport;

    private final ActivityResultLauncher<Intent> importZipLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
                Uri uri = result.getData().getData();
                if (uri == null) return;
                String packName = SaiNawZipHelper.extractZip(this, uri);
                if (packName != null) {
                    prefs.edit().putString("selected_sound_pack", packName).apply();
                    updateSoundPackText();
                    Toast.makeText(this, "Sound Pack Imported!", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "Failed to import", Toast.LENGTH_SHORT).show();
                }
            }
    );

    private final ActivityResultLauncher<Intent> exportZipLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
                Uri uri = result.getData().getData();
                if (uri == null || packToExport == null) return;
                File sourceDir = new File(new File(getFilesDir(), "custom_sound_packs"), packToExport);
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    boolean ok = os != null && SaiNawZipHelper.zipFolder(sourceDir, os);
                    Toast.makeText(this, ok ? "Sound Pack Exported!" : "Export failed", Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(this, "Export failed", Toast.LENGTH_SHORT).show();
                }
            }
    );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSettingsScreen(R.layout.activity_feedback_settings, "Sound & Vibration", true);

        tvVibrateStrengthVal = findViewById(R.id.tv_vibrate_strength_val);
        tvSoundVolumeVal = findViewById(R.id.tv_sound_volume_val);
        tvSoundPackVal = findViewById(R.id.tv_sound_pack_val);

        setupSwitch(R.id.switch_vibrate, "vibrate_on", true);
        setupSwitch(R.id.switch_sound, "sound_on", false);

        updateVibrateText();
        updateSoundText();
        updateSoundPackText();

        findViewById(R.id.layout_vibrate_strength).setOnClickListener(v -> showVibrateDialog());
        findViewById(R.id.layout_sound_volume).setOnClickListener(v -> showSoundDialog());
        findViewById(R.id.layout_sound_pack).setOnClickListener(v -> showSoundPackDialog());
    }

    private void showVibrateDialog() {
        int current = clampIndex(prefs.getInt("vibrate_strength", 0), VIBRATE_OPTIONS.length);
        new AlertDialog.Builder(this)
                .setTitle("Vibration Strength")
                .setSingleChoiceItems(VIBRATE_OPTIONS, current, (dialog, which) -> {
                    prefs.edit().putInt("vibrate_strength", which).apply();
                    updateVibrateText();
                    dialog.dismiss();
                }).show();
    }

    private void showSoundDialog() {
        int current = clampIndex(prefs.getInt("sound_volume", 1), SOUND_OPTIONS.length);
        new AlertDialog.Builder(this)
                .setTitle("Sound Volume")
                .setSingleChoiceItems(SOUND_OPTIONS, current, (dialog, which) -> {
                    prefs.edit().putInt("sound_volume", which).apply();
                    updateSoundText();
                    dialog.dismiss();
                }).show();
    }

    private void showSoundPackDialog() {
        File baseDir = new File(getFilesDir(), "custom_sound_packs");
        if (!baseDir.exists()) baseDir.mkdirs();

        List<String> packs = new ArrayList<>();
        packs.add(DEFAULT_PACK);
        File[] files = baseDir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) packs.add(f.getName());
            }
        }
        packs.add("+ Import New Pack (.zip)");

        String current = prefs.getString("selected_sound_pack", DEFAULT_PACK);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, packs) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView view = (TextView) super.getView(position, convertView, parent);
                String item = getItem(position);
                if (item != null && item.equals(current)) {
                    view.setTextColor(Color.parseColor("#2196F3"));
                    view.setTypeface(null, Typeface.BOLD);
                } else if (item != null && item.startsWith("+")) {
                    view.setTextColor(Color.parseColor("#4CAF50"));
                    view.setTypeface(null, Typeface.BOLD);
                } else {
                    view.setTextColor(Color.BLACK);
                    view.setTypeface(null, Typeface.NORMAL);
                }
                return view;
            }
        };

        ListView listView = new ListView(this);
        listView.setAdapter(adapter);

        packDialog = new AlertDialog.Builder(this)
                .setTitle("Select Sound Pack")
                .setView(listView)
                .create();

        listView.setOnItemClickListener((parent, view, position, id) -> {
            String item = packs.get(position);
            if (item.startsWith("+")) {
                packDialog.dismiss();
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.setType("application/zip");
                importZipLauncher.launch(intent);
            } else {
                prefs.edit().putString("selected_sound_pack", item).apply();
                updateSoundPackText();
                packDialog.dismiss();
            }
        });

        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            String item = packs.get(position);
            if (!DEFAULT_PACK.equals(item) && !item.startsWith("+")) {
                showPackOptionsDialog(item);
            }
            return true;
        });

        packDialog.show();
    }

    private void showPackOptionsDialog(String packName) {
        new AlertDialog.Builder(this)
                .setTitle(packName)
                .setItems(new String[]{"Share / Export", "Delete"}, (dialog, which) -> {
                    if (which == 0) {
                        packDialog.dismiss();
                        packToExport = packName;
                        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("application/zip");
                        intent.putExtra(Intent.EXTRA_TITLE, packName + ".zip");
                        exportZipLauncher.launch(intent);
                    } else if (which == 1) {
                        deletePack(packName);
                        packDialog.dismiss();
                        showSoundPackDialog();
                    }
                }).show();
    }

    private void deletePack(String packName) {
        File dir = new File(new File(getFilesDir(), "custom_sound_packs"), packName);
        if (dir.exists()) {
            File[] files = dir.listFiles();
            if (files != null) for (File f : files) f.delete();
            dir.delete();
        }
        if (packName.equals(prefs.getString("selected_sound_pack", ""))) {
            prefs.edit().putString("selected_sound_pack", DEFAULT_PACK).apply();
            updateSoundPackText();
        }
        Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show();
    }

    private void updateVibrateText() {
        tvVibrateStrengthVal.setText(VIBRATE_OPTIONS[clampIndex(prefs.getInt("vibrate_strength", 0), VIBRATE_OPTIONS.length)]);
    }

    private void updateSoundText() {
        tvSoundVolumeVal.setText(SOUND_OPTIONS[clampIndex(prefs.getInt("sound_volume", 1), SOUND_OPTIONS.length)]);
    }

    private void updateSoundPackText() {
        tvSoundPackVal.setText(prefs.getString("selected_sound_pack", DEFAULT_PACK));
    }

    private static int clampIndex(int value, int length) {
        return (value < 0 || value >= length) ? 0 : value;
    }
}

