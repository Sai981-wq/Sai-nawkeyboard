package com.sainaw.mm.board;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.widget.Button;
import android.widget.RadioGroup;
import android.widget.TextView;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.SwitchCompat;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MyanmarOfflineSettingsActivity extends BaseSettingsActivity {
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

    private final ActivityResultLauncher<Intent> importModelLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
                handleModelUri(result.getData().getData());
            }
    );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        initSettingsScreen(R.layout.activity_myanmar_offline_settings, R.string.offline_myanmar_title, true);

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

        int savedThreads = Math.max(1, Math.min(4,
                prefs.getInt("myanmar_offline_threads", MyanmarOfflineRuntime.DEFAULT_THREADS)));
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
        importModelLauncher.launch(intent);
    }

    private void handleModelUri(Uri uri) {
        if (uri == null) {
            setStatus("Import error [IMPORT_URI_EMPTY]: no file was selected.");
            return;
        }
        setBusy(true);
        setStatus("Checking storage and importing the model...");
        worker.execute(() -> {
            try {
                runtime.importModel(uri, (copied, total) -> runOnUiThread(() -> {
                    if (isUiActive()) {
                        setStatus(String.format(Locale.US, "Importing verified model: %d%%",
                                Math.min(99, copied * 100 / Math.max(1, total))));
                    }
                }));
                runOnUiThread(() -> {
                    if (!isUiActive()) return;
                    setBusy(false);
                    setStatus("Model imported and SHA-256 verified.");
                    showStoredDiagnostics();
                });
            } catch (MyanmarOfflineRuntime.ModelException e) {
                runOnUiThread(() -> {
                    if (!isUiActive()) return;
                    setBusy(false);
                    setStatus("Import error [" + e.code + ", " + e.returnCode + "]: " + e.getMessage());
                });
            }
        });
    }

    private void testModel() {
        final int threads = threadCount(threadGroup.getCheckedRadioButtonId());
        setBusy(true);
        setStatus("Preparing model...");
        worker.execute(() -> {
            long start = SystemClock.elapsedRealtime();
            String timings = prefs.getString("myanmar_offline_thread_timings", "not run");
            try {
                MyanmarOfflineRuntime.InferenceResult result = runtime.testModel(threads);
                long total = SystemClock.elapsedRealtime() - start;
                String summary = String.format(Locale.US,
                        "load_ms=%d\nraw_sec=1.00\ntrimmed_sec=1.00\nrms=810.0\npeak=1147\ndecode_ms=%d\ntotal_ms=%d\nreturn_code=%d\nerror=none\ntest=synthetic_tone\nthreads_ms=%s",
                        result.loadMs, result.decodeMs, total, result.returnCode, timings);
                prefs.edit().putString("myanmar_offline_last_summary", summary).apply();
                runOnUiThread(() -> {
                    if (!isUiActive()) return;
                    setBusy(false);
                    setStatus("Model load and ONNX inference test passed.");
                    showStoredDiagnostics();
                });
            } catch (MyanmarOfflineRuntime.ModelException e) {
                saveErrorSummary(SystemClock.elapsedRealtime() - start, e, timings, false);
                runOnUiThread(() -> {
                    if (!isUiActive()) return;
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
            long start = SystemClock.elapsedRealtime();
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
                    if (!isUiActive()) return;
                    setBusy(false);
                    setStatus("Thread benchmark complete. Timings use synthetic audio.");
                    showStoredDiagnostics();
                });
            } catch (MyanmarOfflineRuntime.ModelException e) {
                String timings = prefs.getString("myanmar_offline_thread_timings", "not run");
                saveErrorSummary(SystemClock.elapsedRealtime() - start, e, timings, true);
                runOnUiThread(() -> {
                    if (!isUiActive()) return;
                    setBusy(false);
                    setStatus("Benchmark error [" + e.code + ", " + e.returnCode + "]: " + e.getMessage());
                    showStoredDiagnostics();
                });
            }
        });
    }

    private void saveErrorSummary(long totalMs, MyanmarOfflineRuntime.ModelException e,
                                  String timings, boolean includeTestTag) {
        String summary = "load_ms=unknown\nraw_sec=1.00\ntrimmed_sec=1.00\nrms=810.0\npeak=1147\ndecode_ms=unknown\ntotal_ms="
                + totalMs + "\nreturn_code=" + e.returnCode
                + "\nerror=" + e.code + ": " + e.getMessage()
                + (includeTestTag ? "\ntest=synthetic_tone" : "")
                + "\nthreads_ms=" + timings;
        prefs.edit().putString("myanmar_offline_last_summary", summary).apply();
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
                    if (!isUiActive()) return;
                    setBusy(false);
                    setStatus(removed ? "Model removed." : "Removal queued until the active inference finishes.");
                    showStoredDiagnostics();
                });
            } catch (MyanmarOfflineRuntime.ModelException e) {
                runOnUiThread(() -> {
                    if (!isUiActive()) return;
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

    private static String formatSummary(String raw) {
        if (raw == null || raw.isEmpty()) return "No model run recorded.";
        String[] lines = raw.split("\n");
        StringBuilder out = new StringBuilder(raw.length() + 32);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) out.append('\n');
            String line = lines[i];
            if (line.startsWith("load_ms=")) out.append("Model load (ms): ").append(line.substring(8));
            else if (line.startsWith("raw_sec=")) out.append("Raw audio (sec): ").append(line.substring(8));
            else if (line.startsWith("trimmed_sec=")) out.append("Trimmed audio (sec): ").append(line.substring(12));
            else if (line.startsWith("rms=")) out.append("RMS: ").append(line.substring(4));
            else if (line.startsWith("peak=")) out.append("Peak: ").append(line.substring(5));
            else if (line.startsWith("decode_ms=")) out.append("Decode (ms): ").append(line.substring(10));
            else if (line.startsWith("total_ms=")) out.append("Total (ms): ").append(line.substring(9));
            else if (line.startsWith("return_code=")) out.append("Return code: ").append(line.substring(12));
            else if (line.startsWith("error=")) out.append("Error: ").append(line.substring(6));
            else if (line.startsWith("test=")) out.append("Test input: ").append(line.substring(5));
            else if (line.startsWith("threads_ms=")) out.append("Threads (ms): ").append(line.substring(11));
            else if (line.startsWith("commit=")) out.append("Commit: ").append(line.substring(7));
            else if (line.startsWith("chars=")) out.append("Characters: ").append(line.substring(6));
            else out.append(line);
        }
        return out.toString();
    }

    private static String formatThreadTimes(String value) {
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
        for (int i = 0; i < threadGroup.getChildCount(); i++) {
            threadGroup.getChildAt(i).setEnabled(!busy);
        }
    }

    private boolean isUiActive() {
        return !isFinishing() && (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1 || !isDestroyed());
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

