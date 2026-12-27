package com.sainaw.mm.board;

import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Button;
import android.widget.RadioGroup;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MyanmarOfflineSettingsActivity extends AppCompatActivity {
    private static final int REQUEST_MODEL = 8101;
    private SharedPreferences prefs;
    private MyanmarOfflineRuntime runtime;
    private ExecutorService worker;
    private SwitchCompat enabledSwitch;
    private RadioGroup threadGroup;
    private TextView statusView;
    private TextView summaryView;
    private TextView threadTimesView;
    private Button importButton;
    private Button testButton;
    private Button benchmarkButton;
    private Button removeButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_myanmar_offline_settings);
        if (getSupportActionBar() != null) getSupportActionBar().setTitle(R.string.offline_myanmar_title);
        prefs = getSharedPreferences("KeyboardPrefs", MODE_PRIVATE);
        runtime = MyanmarOfflineRuntime.getInstance(this);
        worker = Executors.newSingleThreadExecutor();
        enabledSwitch = findViewById(R.id.switch_myanmar_offline_enabled);
        threadGroup = findViewById(R.id.radio_myanmar_offline_threads);
        statusView = findViewById(R.id.myanmar_offline_status);
        summaryView = findViewById(R.id.myanmar_offline_summary);
        threadTimesView = findViewById(R.id.myanmar_offline_thread_times);
        importButton = findViewById(R.id.btn_import_myanmar_model);
        testButton = findViewById(R.id.btn_test_myanmar_model);
        benchmarkButton = findViewById(R.id.btn_benchmark_myanmar_threads);
        removeButton = findViewById(R.id.btn_remove_myanmar_model);
        enabledSwitch.setChecked(prefs.getBoolean("myanmar_offline_enabled", false));
        enabledSwitch.setOnCheckedChangeListener((button, checked) -> {
            prefs.edit().putBoolean("myanmar_offline_enabled", checked).apply();
            statusView.setText(checked ? "Offline Myanmar ON" : "Offline Myanmar OFF");
        });
        int savedThreads = Math.max(1, Math.min(4, prefs.getInt("myanmar_offline_threads", 2)));
        threadGroup.check(threadId(savedThreads));
        threadGroup.setOnCheckedChangeListener((group, checkedId) -> {
            int threads = threadCount(checkedId);
            prefs.edit().putInt("myanmar_offline_threads", threads).apply();
            statusView.setText("Thread count set to " + threads + ".");
        });
        importButton.setOnClickListener(v -> chooseModel());
        testButton.setOnClickListener(v -> testModel());
        benchmarkButton.setOnClickListener(v -> benchmarkThreads());
        removeButton.setOnClickListener(v -> confirmRemove());
        showStoredDiagnostics();
    }

    private void chooseModel() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/octet-stream");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_MODEL);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_MODEL || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) {
            setStatus("Import error [IMPORT_URI_EMPTY]: no file was selected.");
            return;
        }
        setBusy(true);
        setStatus("Checking storage and importing the model...");
        worker.execute(() -> {
            try {
                runtime.importModel(uri, (copied, total) -> runOnUiThread(() -> {
                    if (!isFinishing()) setStatus(String.format(Locale.US,
                            "Importing verified model: %d%%", Math.min(99, copied * 100 / Math.max(1, total))));
                }));
                runOnUiThread(() -> {
                    setBusy(false);
                    setStatus("Model imported and SHA-256 verified.");
                    showStoredDiagnostics();
                });
            } catch (MyanmarOfflineRuntime.ModelException e) {
                runOnUiThread(() -> {
                    setBusy(false);
                    setStatus("Import error [" + e.code + ", " + e.returnCode + "]: " + e.getMessage());
                });
            }
        });
    }

    private void testModel() {
        final int threads = selectedThreads();
        setBusy(true);
        setStatus("Preparing model...");
        worker.execute(() -> {
            long start = android.os.SystemClock.elapsedRealtime();
            try {
                MyanmarOfflineRuntime.InferenceResult result = runtime.testModel(threads);
                long total = android.os.SystemClock.elapsedRealtime() - start;
                String summary = String.format(Locale.US,
                        "load_ms=%d\nraw_sec=1.00\ntrimmed_sec=1.00\nrms=810.0\npeak=1147\ndecode_ms=%d\ntotal_ms=%d\nreturn_code=%d\nerror=none\ntest=synthetic_tone\nthreads_ms=%s",
                        result.loadMs, result.decodeMs, total, result.returnCode,
                        prefs.getString("myanmar_offline_thread_timings", "not run"));
                prefs.edit().putString("myanmar_offline_last_summary", summary).apply();
                runOnUiThread(() -> {
                    setBusy(false);
                    setStatus("Model load and ONNX inference test passed.");
                    showStoredDiagnostics();
                });
            } catch (MyanmarOfflineRuntime.ModelException e) {
                String summary = "load_ms=unknown\nraw_sec=1.00\ntrimmed_sec=1.00\nrms=810.0\npeak=1147\ndecode_ms=unknown\ntotal_ms="
                        + (android.os.SystemClock.elapsedRealtime() - start) + "\nreturn_code=" + e.returnCode
                        + "\nerror=" + e.code + ": " + e.getMessage() + "\nthreads_ms="
                        + prefs.getString("myanmar_offline_thread_timings", "not run");
                prefs.edit().putString("myanmar_offline_last_summary", summary).apply();
                runOnUiThread(() -> {
                    setBusy(false);
                    setStatus("Model test error [" + e.code + ", " + e.returnCode + "]: " + e.getMessage());
                    showStoredDiagnostics();
                });
            }
        });
    }

    private void benchmarkThreads() {
        setBusy(true);
        setStatus("Running ONNX thread benchmark (synthetic audio)...");
        worker.execute(() -> {
            long start = android.os.SystemClock.elapsedRealtime();
            try {
                MyanmarOfflineRuntime.BenchmarkResult result = runtime.benchmarkThreads();
                String timings = result.toPreferenceValue();
                prefs.edit().putString("myanmar_offline_thread_timings", timings).apply();
                String summary = "load_ms=1:" + result.loadMs[0] + ",2:" + result.loadMs[1]
                        + ",3:" + result.loadMs[2] + ",4:" + result.loadMs[3]
                        + "\nraw_sec=1.00\ntrimmed_sec=1.00\nrms=810.0\npeak=1147\ndecode_ms=1:" + result.decodeMs[0]
                        + ",2:" + result.decodeMs[1] + ",3:" + result.decodeMs[2] + ",4:" + result.decodeMs[3]
                        + "\ntotal_ms=see per-thread decode\nreturn_code=0\nerror=none\ntest=synthetic_tone"
                        + "\nthreads_ms=" + timings;
                prefs.edit().putString("myanmar_offline_last_summary", summary).apply();
                runOnUiThread(() -> {
                    setBusy(false);
                    setStatus("Thread benchmark complete. Timings use synthetic audio.");
                    showStoredDiagnostics();
                });
            } catch (MyanmarOfflineRuntime.ModelException e) {
                String summary = "load_ms=unknown\nraw_sec=1.00\ntrimmed_sec=1.00\nrms=810.0\npeak=1147\ndecode_ms=unknown\ntotal_ms="
                        + (android.os.SystemClock.elapsedRealtime() - start) + "\nreturn_code=" + e.returnCode
                        + "\nerror=" + e.code + ": " + e.getMessage() + "\ntest=synthetic_tone\nthreads_ms="
                        + prefs.getString("myanmar_offline_thread_timings", "not run");
                prefs.edit().putString("myanmar_offline_last_summary", summary).apply();
                runOnUiThread(() -> {
                    setBusy(false);
                    setStatus("Benchmark error [" + e.code + ", " + e.returnCode + "]: " + e.getMessage());
                    showStoredDiagnostics();
                });
            }
        });
    }

    private void confirmRemove() {
        new AlertDialog.Builder(this)
                .setTitle("Remove Offline Myanmar model?")
                .setMessage("The imported ONNX model and its verification marker will be deleted from this app.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove", (dialog, which) -> removeModel())
                .show();
    }

    private void removeModel() {
        setBusy(true);
        worker.execute(() -> {
            try {
                boolean removed = runtime.removeModel();
                runOnUiThread(() -> {
                    setBusy(false);
                    setStatus(removed ? "Model removed." : "Removal queued until the active inference finishes.");
                    showStoredDiagnostics();
                });
            } catch (MyanmarOfflineRuntime.ModelException e) {
                runOnUiThread(() -> {
                    setBusy(false);
                    setStatus("Remove error [" + e.code + ", " + e.returnCode + "]: " + e.getMessage());
                });
            }
        });
    }

    private void showStoredDiagnostics() {
        String raw = prefs.getString("myanmar_offline_last_summary", "No model run recorded.");
        summaryView.setText(formatSummary(raw));
        String timings = prefs.getString("myanmar_offline_thread_timings", "not run");
        threadTimesView.setText("Decode time by thread count (synthetic benchmark): " + formatThreadTimes(timings));
    }

    private String formatSummary(String raw) {
        return raw.replace("load_ms=", "Model load (ms): ")
                .replace("raw_sec=", "Raw audio (sec): ")
                .replace("trimmed_sec=", "Trimmed audio (sec): ")
                .replace("rms=", "RMS: ")
                .replace("peak=", "Peak: ")
                .replace("decode_ms=", "Decode (ms): ")
                .replace("total_ms=", "Total (ms): ")
                .replace("return_code=", "Return code: ")
                .replace("error=", "Error: ")
                .replace("test=", "Test input: ")
                .replace("threads_ms=", "Threads (ms): ")
                .replace("commit=", "Commit: ")
                .replace("chars=", "Characters: ");
    }

    private String formatThreadTimes(String value) {
        if (value == null || value.isEmpty() || "not run".equals(value)) return "not run";
        return value.replace(';', ' ').replace('=', ':') + " ms";
    }

    private void setStatus(String text) {
        statusView.setText(text == null || text.trim().isEmpty() ? "Status unavailable." : text);
    }

    private void setBusy(boolean busy) {
        importButton.setEnabled(!busy);
        testButton.setEnabled(!busy);
        benchmarkButton.setEnabled(!busy);
        removeButton.setEnabled(!busy);
        enabledSwitch.setEnabled(!busy);
        threadGroup.setEnabled(!busy);
        for (int i = 0; i < threadGroup.getChildCount(); i++) threadGroup.getChildAt(i).setEnabled(!busy);
    }

    private int selectedThreads() {
        return threadCount(threadGroup.getCheckedRadioButtonId());
    }

    private int threadId(int count) {
        switch (count) {
            case 1: return R.id.radio_myanmar_thread_1;
            case 3: return R.id.radio_myanmar_thread_3;
            case 4: return R.id.radio_myanmar_thread_4;
            default: return R.id.radio_myanmar_thread_2;
        }
    }

    private int threadCount(int id) {
        if (id == R.id.radio_myanmar_thread_1) return 1;
        if (id == R.id.radio_myanmar_thread_3) return 3;
        if (id == R.id.radio_myanmar_thread_4) return 4;
        return 2;
    }

    @Override
    protected void onDestroy() {
        if (worker != null) worker.shutdown();
        super.onDestroy();
    }
}
