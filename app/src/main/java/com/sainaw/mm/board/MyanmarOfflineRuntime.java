package com.sainaw.mm.board;

import android.content.Context;
import android.net.Uri;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Log;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class MyanmarOfflineRuntime {
    static final String TAG = "MyanmarOfflineSTT";
    static final long EXPECTED_MODEL_SIZE = 31132682L;
    static final String EXPECTED_MODEL_SHA256 = "750fc694f19af62c2c4213d6a0122c874ca7f42243d78706e58acc2b79a90ef6";
    static final String MODEL_VERSION = "freococo-mm-onnx-int8-audit-2026-12-27";
    static final int DEFAULT_THREADS = 2;
    static final long IDLE_RELEASE_MS = 150000L;
    private static final long STORAGE_HEADROOM = 2L * 1024L * 1024L;
    private static final long IMPORT_PROGRESS_STEP = 512L * 1024L;
    private static final int IMPORT_BUFFER_BYTES = 256 * 1024;
    private static final Object INSTANCE_LOCK = new Object();
    private static volatile MyanmarOfflineRuntime instance;

    private static final Pattern MYANMAR_CHAR_CHECK = Pattern.compile("[\\u1000-\\u109F\\uAA60-\\uAA7F\\uA9E0-\\uA9FF]");
    private static final Pattern MYANMAR_INTER_SPACE = Pattern.compile(
            "(?<=[\\u1000-\\u109F\\uAA60-\\uAA7F\\uA9E0-\\uA9FF])[\\t \\u00A0]+(?=[\\u1000-\\u109F\\uAA60-\\uAA7F\\uA9E0-\\uA9FF])");
    private static final Pattern MYANMAR_PUNCT_SPACE = Pattern.compile("[\\t \\u00A0]+(?=[\\u104A\\u104B])");
    private static final Pattern ZERO_AS_WA = Pattern.compile("\\u1040(?=[\\u102B-\\u103E])");
    private static final Pattern SEVEN_AS_RA = Pattern.compile("\\u1047(?=[\\u102B-\\u103E])");
    private static final Pattern U_II_TO_UU = Pattern.compile("\\u1025\\u102E");
    private static final Pattern U_ASAT_TO_NYA = Pattern.compile("\\u1025\\u103A");
    private static final Pattern U_AA_TO_NYA = Pattern.compile("\\u1025\\u102C");
    private static final Pattern MEDIAL_BEFORE_SIGNS = Pattern.compile(
            "([\\u102B-\\u1032\\u1036\\u1037\\u1038]+)([\\u103B-\\u103E]+)");
    private static final Pattern MEDIAL_WA_ORDER = Pattern.compile("(\\u103D)([\\u103B\\u103C]+)");
    private static final Pattern MEDIAL_HA_ORDER = Pattern.compile("(\\u103E)([\\u103B\\u103C\\u103D]+)");
    private static final Pattern E_BEFORE_AA_U = Pattern.compile("([\\u102B\\u102C\\u102F\\u1030]+)(\\u1031)");
    private static final Pattern I_BEFORE_U = Pattern.compile("([\\u102F\\u1030]+)([\\u102D\\u102E]+)");
    private static final Pattern U_BEFORE_ANUSVARA = Pattern.compile("(\\u1036)([\\u102F\\u1030]+)");
    private static final Pattern DOT_BELOW_AFTER_VOWEL = Pattern.compile("(\\u1037)([\\u102B-\\u1032\\u1036]+)");
    private static final Pattern VISARGA_FINAL = Pattern.compile("(\\u1038)([\\u102B-\\u1032\\u1036\\u1037\\u103A]+)");
    private static final Pattern DUP_MYANMAR_MARK = Pattern.compile("([\\u102B-\\u1032\\u1036-\\u103E])\\1+");
    private static final Pattern DUP_MYANMAR_PUNCT = Pattern.compile("([\\u104A\\u104B])\\1+");

    private final Context appContext;
    private final Object lock = new Object();
    private final ScheduledExecutorService idleExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "MyanmarModelIdleRelease");
        thread.setDaemon(true);
        return thread;
    });
    private final File modelDir;
    private final File modelFile;
    private final File markerFile;
    private final File optModelFile;
    private final File optMetaFile;
    private volatile OrtEnvironment environment;
    private volatile OrtSession session;
    private volatile String[] idToToken;
    private volatile int loadedThreads;
    private volatile boolean verifiedInMemory;
    private ScheduledFuture<?> idleTask;
    private boolean busy;
    private boolean importing;
    private boolean loading;
    private boolean releasePending;
    private boolean removePending;

    interface ImportProgress {
        void onProgress(long bytesCopied, long totalBytes);
    }

    static final class ModelException extends Exception {
        final String code;
        final int returnCode;

        ModelException(String code, int returnCode, String message) {
            super(message);
            this.code = code;
            this.returnCode = returnCode;
        }

        ModelException(String code, int returnCode, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
            this.returnCode = returnCode;
        }
    }

    static final class InferenceResult {
        final String text;
        final long loadMs;
        final long decodeMs;
        final int returnCode;

        InferenceResult(String text, long loadMs, long decodeMs, int returnCode) {
            this.text = text;
            this.loadMs = loadMs;
            this.decodeMs = decodeMs;
            this.returnCode = returnCode;
        }
    }

    static final class BenchmarkResult {
        final long[] loadMs;
        final long[] decodeMs;

        BenchmarkResult(long[] loadMs, long[] decodeMs) {
            this.loadMs = loadMs;
            this.decodeMs = decodeMs;
        }

        String toPreferenceValue() {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                if (i > 0) out.append(';');
                out.append(i + 1).append('=').append(decodeMs[i]);
            }
            return out.toString();
        }

        String toDisplayValue() {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                if (i > 0) out.append("  ");
                out.append(i + 1).append(": ").append(decodeMs[i]).append(" ms");
            }
            return out.toString();
        }
    }

    private static final class LoadResult {
        final OrtSession session;
        final long loadMs;

        LoadResult(OrtSession session, long loadMs) {
            this.session = session;
            this.loadMs = loadMs;
        }
    }

    private MyanmarOfflineRuntime(Context context) {
        appContext = context.getApplicationContext();
        modelDir = new File(appContext.getFilesDir(), "myanmar-model");
        modelFile = new File(modelDir, "freococo-int8.onnx");
        markerFile = new File(modelDir, ".verified");
        optModelFile = new File(modelDir, "freococo-int8.opt.onnx");
        optMetaFile = new File(modelDir, ".opt-meta");
    }

    static MyanmarOfflineRuntime getInstance(Context context) {
        MyanmarOfflineRuntime current = instance;
        if (current != null) return current;
        synchronized (INSTANCE_LOCK) {
            if (instance == null) instance = new MyanmarOfflineRuntime(context);
            return instance;
        }
    }

    boolean isLoaded() {
        return session != null;
    }

    File getModelFile() {
        return modelFile;
    }

    File getVerifiedMarkerFile() {
        return markerFile;
    }

    long prepare(int threads) throws ModelException {
        int requestedThreads = Math.max(1, Math.min(4, threads));
        OrtSession oldSession = null;
        synchronized (lock) {
            waitForPendingLoadLocked();
            if (busy || importing) {
                throw new ModelException("ENGINE_BUSY", -25, "A model decode or import is still running.");
            }
            cancelIdleReleaseLocked();
            if (session != null && loadedThreads == requestedThreads) {
                scheduleIdleReleaseLocked();
                return 0L;
            }
            oldSession = session;
            session = null;
            loadedThreads = 0;
            loading = true;
            releasePending = false;
        }
        closeSessionQuietly(oldSession);
        boolean completed = false;
        OrtSession toClose = null;
        boolean throwRemoved = false;
        long loadMs = 0L;
        try {
            LoadResult loaded = loadSessionInternal(requestedThreads);
            loadMs = loaded.loadMs;
            synchronized (lock) {
                loading = false;
                if (removePending) {
                    handleDeferredRemoveLocked();
                    releasePending = false;
                    toClose = loaded.session;
                    throwRemoved = true;
                } else if (releasePending) {
                    releasePending = false;
                    toClose = loaded.session;
                } else {
                    session = loaded.session;
                    loadedThreads = requestedThreads;
                    scheduleIdleReleaseLocked();
                }
                lock.notifyAll();
            }
            completed = true;
        } finally {
            if (!completed) {
                synchronized (lock) {
                    loading = false;
                    if (removePending) handleDeferredRemoveLocked();
                    releasePending = false;
                    lock.notifyAll();
                }
            }
        }
        closeSessionQuietly(toClose);
        if (throwRemoved) {
            throw new ModelException("MODEL_REMOVED", -40, "Model was removed while loading.");
        }
        return loadMs;
    }

    void importModel(Uri uri, ImportProgress progress) throws ModelException {
        OrtSession oldSession;
        synchronized (lock) {
            if (busy || importing || loading) {
                throw new ModelException("ENGINE_BUSY", -11, "A model decode or import is still running.");
            }
            cancelIdleReleaseLocked();
            oldSession = session;
            session = null;
            loadedThreads = 0;
            verifiedInMemory = false;
            importing = true;
            releasePending = false;
            removePending = false;
        }
        closeSessionQuietly(oldSession);
        try {
            importModelInternal(uri, progress);
        } finally {
            synchronized (lock) {
                importing = false;
                lock.notifyAll();
            }
        }
    }

    private void importModelInternal(Uri uri, ImportProgress progress) throws ModelException {
        boolean bundledAsset = uri == null;
        if (!modelDir.exists() && !modelDir.mkdirs()) {
            throw new ModelException("MODEL_DIRECTORY", -12, "Unable to create the private model directory.");
        }
        long available;
        try {
            available = new StatFs(appContext.getFilesDir().getAbsolutePath()).getAvailableBytes();
        } catch (RuntimeException e) {
            throw new ModelException("STORAGE_CHECK", -13, "Unable to check available private storage.", e);
        }
        if (available < EXPECTED_MODEL_SIZE + STORAGE_HEADROOM) {
            throw new ModelException("INSUFFICIENT_STORAGE", -14,
                    String.format(Locale.US, "Need at least %d bytes of available storage; found %d bytes.",
                            EXPECTED_MODEL_SIZE + STORAGE_HEADROOM, available));
        }
        File part = new File(modelDir, "freococo-int8.onnx.importing");
        File markerPart = new File(modelDir, ".verified.importing");
        File backup = new File(modelDir, "freococo-int8.onnx.previous");
        if (part.exists() && !part.delete()) {
            throw new ModelException("IMPORT_TEMP_CLEANUP", -15, "Unable to clear a previous incomplete import.");
        }
        MessageDigest digest = newSha256();
        long copied = 0L;
        long lastReported = 0L;
        Log.i(TAG, "stage=import_start expected_bytes=" + EXPECTED_MODEL_SIZE
                + (bundledAsset ? " source=bundled_asset" : " uri=" + uri.getScheme()));
        try (InputStream input = bundledAsset ? appContext.getAssets().open("freococo-int8.onnx")
                : appContext.getContentResolver().openInputStream(uri);
             FileOutputStream output = new FileOutputStream(part, false)) {
            if (input == null) {
                throw new IOException(bundledAsset
                        ? "The bundled model asset could not be opened." : "The selected URI could not be opened.");
            }
            byte[] buffer = new byte[IMPORT_BUFFER_BYTES];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count == 0) continue;
                copied += count;
                if (copied > EXPECTED_MODEL_SIZE) {
                    throw new ModelException("MODEL_SIZE_MISMATCH", -16,
                            "Selected model is larger than the audited model file.");
                }
                output.write(buffer, 0, count);
                digest.update(buffer, 0, count);
                if (progress != null && (copied - lastReported >= IMPORT_PROGRESS_STEP || copied == EXPECTED_MODEL_SIZE)) {
                    lastReported = copied;
                    progress.onProgress(copied, EXPECTED_MODEL_SIZE);
                }
            }
            output.getFD().sync();
        } catch (ModelException e) {
            deleteQuietly(part);
            throw e;
        } catch (Exception e) {
            deleteQuietly(part);
            throw new ModelException("IMPORT_READ", -17, "Unable to read the selected model: " + safeMessage(e), e);
        }
        if (copied != EXPECTED_MODEL_SIZE) {
            deleteQuietly(part);
            throw new ModelException("MODEL_SIZE_MISMATCH", -18,
                    String.format(Locale.US, "Expected %d bytes, received %d bytes.", EXPECTED_MODEL_SIZE, copied));
        }
        String actualHash = toHex(digest.digest());
        if (!EXPECTED_MODEL_SHA256.equals(actualHash)) {
            deleteQuietly(part);
            throw new ModelException("MODEL_SHA256_MISMATCH", -19,
                    "SHA-256 mismatch. Expected " + EXPECTED_MODEL_SHA256 + ", received " + actualHash + ".");
        }
        Log.i(TAG, "stage=import_verified bytes=" + copied + " sha256=" + actualHash);
        part.setLastModified(System.currentTimeMillis());
        if (backup.exists()) deleteQuietly(backup);
        boolean hadOld = modelFile.exists();
        if (hadOld && !modelFile.renameTo(backup)) {
            deleteQuietly(part);
            throw new ModelException("MODEL_REPLACE_BACKUP", -20, "Unable to stage the existing model for replacement.");
        }
        if (!part.renameTo(modelFile)) {
            if (hadOld) backup.renameTo(modelFile);
            deleteQuietly(part);
            throw new ModelException("MODEL_ATOMIC_RENAME", -21, "Unable to atomically install the verified model.");
        }
        String marker = markerContents(modelFile);
        try (FileOutputStream output = new FileOutputStream(markerPart, false)) {
            output.write(marker.getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        } catch (IOException e) {
            deleteQuietly(modelFile);
            if (hadOld) backup.renameTo(modelFile);
            deleteQuietly(markerPart);
            throw new ModelException("MARKER_WRITE", -22, "Unable to write the model verification marker.", e);
        }
        if (markerFile.exists() && !markerFile.delete()) {
            deleteQuietly(modelFile);
            if (hadOld) backup.renameTo(modelFile);
            deleteQuietly(markerPart);
            throw new ModelException("MARKER_REPLACE", -23, "Unable to replace the model verification marker.");
        }
        if (!markerPart.renameTo(markerFile)) {
            deleteQuietly(modelFile);
            if (hadOld) backup.renameTo(modelFile);
            deleteQuietly(markerPart);
            throw new ModelException("MARKER_ATOMIC_RENAME", -24, "Unable to atomically install the verification marker.");
        }
        deleteQuietly(backup);
        deleteQuietly(optModelFile);
        deleteQuietly(optMetaFile);
        verifiedInMemory = true;
        Log.i(TAG, "stage=import_complete bytes=" + copied + " sha256=" + actualHash + " marker=" + markerFile.getName());
    }

    InferenceResult transcribe(float[] samples, int threads) throws ModelException {
        if (samples == null || samples.length == 0) {
            throw new ModelException("AUDIO_EMPTY", -30, "No audio samples were provided.");
        }
        int requestedThreads = Math.max(1, Math.min(4, threads));
        OrtSession localSession = null;
        OrtSession oldSession = null;
        long loadMs = 0L;
        boolean needLoad = false;
        synchronized (lock) {
            waitForPendingLoadLocked();
            if (busy || importing) {
                throw new ModelException("ENGINE_BUSY", -31, "Another model inference or import is already running.");
            }
            cancelIdleReleaseLocked();
            releasePending = false;
            if (session != null && loadedThreads == requestedThreads) {
                busy = true;
                localSession = session;
            } else {
                oldSession = session;
                session = null;
                loadedThreads = 0;
                loading = true;
                needLoad = true;
            }
        }
        if (needLoad) {
            closeSessionQuietly(oldSession);
            boolean completed = false;
            OrtSession toClose = null;
            boolean throwRemoved = false;
            try {
                LoadResult loaded = loadSessionInternal(requestedThreads);
                loadMs = loaded.loadMs;
                synchronized (lock) {
                    loading = false;
                    if (removePending) {
                        handleDeferredRemoveLocked();
                        releasePending = false;
                        toClose = loaded.session;
                        throwRemoved = true;
                    } else {
                        session = loaded.session;
                        loadedThreads = requestedThreads;
                        busy = true;
                        localSession = loaded.session;
                    }
                    lock.notifyAll();
                }
                completed = true;
            } finally {
                if (!completed) {
                    synchronized (lock) {
                        loading = false;
                        if (removePending) handleDeferredRemoveLocked();
                        releasePending = false;
                        lock.notifyAll();
                    }
                }
            }
            if (throwRemoved) {
                closeSessionQuietly(toClose);
                throw new ModelException("MODEL_REMOVED", -40, "Model was removed while loading.");
            }
        }
        long decodeStart = SystemClock.elapsedRealtime();
        try {
            ByteBuffer bytes = ByteBuffer.allocateDirect(samples.length * 4).order(ByteOrder.nativeOrder());
            FloatBuffer floats = bytes.asFloatBuffer();
            floats.put(samples);
            floats.rewind();
            Map<String, OnnxTensor> inputs = new HashMap<>(1);
            String text;
            try (OnnxTensor input = OnnxTensor.createTensor(environment, floats,
                    new long[]{1L, samples.length})) {
                inputs.put("audio", input);
                try (OrtSession.Result results = localSession.run(inputs)) {
                    OnnxValue value = results.get(0);
                    text = decode(value.getValue());
                }
            }
            long decodeMs = SystemClock.elapsedRealtime() - decodeStart;
            Log.i(TAG, "stage=inference_complete return_code=0 samples=" + samples.length
                    + " frames_text_chars=" + text.codePointCount(0, text.length()) + " decode_ms=" + decodeMs);
            return new InferenceResult(text, loadMs, decodeMs, 0);
        } catch (OrtException e) {
            String code = "ORT_" + e.getCode().name();
            Log.e(TAG, "stage=inference_error return_code=" + code + " message=" + safeMessage(e), e);
            throw new ModelException(code, -32, safeMessage(e), e);
        } catch (ModelException e) {
            Log.e(TAG, "stage=inference_error return_code=" + e.code + " message=" + safeMessage(e), e);
            throw e;
        } catch (RuntimeException | LinkageError e) {
            String code = "DECODE_" + e.getClass().getSimpleName();
            Log.e(TAG, "stage=inference_error return_code=" + code + " message=" + safeMessage(e), e);
            throw new ModelException(code, -33, safeMessage(e), e);
        } finally {
            finishRun();
        }
    }

    InferenceResult testModel(int threads) throws ModelException {
        float[] test = new float[16000];
        for (int i = 0; i < test.length; i++) {
            test[i] = (float) (0.035 * Math.sin(2.0 * Math.PI * 220.0 * i / 16000.0));
        }
        return transcribe(test, threads);
    }

    BenchmarkResult benchmarkThreads() throws ModelException {
        long[] loads = new long[4];
        long[] decodes = new long[4];
        float[] test = new float[16000];
        for (int i = 0; i < test.length; i++) {
            test[i] = (float) (0.035 * Math.sin(2.0 * Math.PI * 220.0 * i / 16000.0));
        }
        for (int i = 0; i < 4; i++) {
            InferenceResult result = transcribe(test, i + 1);
            loads[i] = result.loadMs;
            decodes[i] = result.decodeMs;
        }
        return new BenchmarkResult(loads, decodes);
    }

    void requestRelease() {
        final OrtSession toClose;
        synchronized (lock) {
            if (busy || loading) {
                releasePending = true;
                Log.i(TAG, "stage=release_deferred reason=active_operation");
                return;
            }
            cancelIdleReleaseLocked();
            toClose = session;
            session = null;
            loadedThreads = 0;
        }
        if (toClose != null) {
            idleExecutor.execute(() -> closeSessionQuietly(toClose));
        }
    }

    void onTrimMemoryBackground() {
        Log.i(TAG, "stage=trim_memory_background");
        requestRelease();
    }

    boolean removeModel() throws ModelException {
        final OrtSession toClose;
        synchronized (lock) {
            if (importing) {
                throw new ModelException("MODEL_IMPORTING", -55, "Wait for model import to finish before removal.");
            }
            if (busy || loading) {
                removePending = true;
                releasePending = true;
                Log.i(TAG, "stage=model_remove_deferred reason=active_operation");
                return false;
            }
            cancelIdleReleaseLocked();
            toClose = session;
            session = null;
            loadedThreads = 0;
            verifiedInMemory = false;
            deleteModelFilesLocked();
            Log.i(TAG, "stage=model_removed");
        }
        if (toClose != null) {
            idleExecutor.execute(() -> closeSessionQuietly(toClose));
        }
        return true;
    }

    private void waitForPendingLoadLocked() throws ModelException {
        while (loading) {
            try {
                lock.wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ModelException("LOAD_INTERRUPTED", -26, "Interrupted while waiting for model load.", e);
            }
        }
    }

    private LoadResult loadSessionInternal(int threads) throws ModelException {
        long start = SystemClock.elapsedRealtime();
        Log.i(TAG, "stage=model_load_start threads=" + threads);
        boolean valid = verifiedInMemory && modelFile.isFile() && modelFile.length() == EXPECTED_MODEL_SIZE;
        if (!valid) {
            valid = hasVerifiedModel();
            if (valid) verifiedInMemory = true;
        }
        if (!valid) {
            importModelInternal(null, null);
        }
        if (!modelFile.isFile()) {
            throw new ModelException("MODEL_NOT_IMPORTED", -40,
                    "Model not found. Import the audited .onnx file in Offline Myanmar settings.");
        }
        if (modelFile.length() != EXPECTED_MODEL_SIZE) {
            verifiedInMemory = false;
            throw new ModelException("MODEL_SIZE_CHANGED", -41,
                    "Installed model size no longer matches the audited file; import it again.");
        }
        try {
            if (idToToken == null) idToToken = readVocabulary();
            if (environment == null) environment = OrtEnvironment.getEnvironment();
            String ortVersion = environment.getVersion();
            OrtSession created = null;
            if (hasValidOptModel(ortVersion)) {
                try {
                    OrtSession.SessionOptions optOptions = createBaseOptions(threads,
                            OrtSession.SessionOptions.OptLevel.NO_OPT);
                    try {
                        created = createAndValidateSession(environment, optModelFile.getAbsolutePath(), optOptions);
                        Log.i(TAG, "stage=model_load_cache_hit opt_bytes=" + optModelFile.length());
                    } finally {
                        optOptions.close();
                    }
                } catch (OrtException | RuntimeException | LinkageError e) {
                    Log.w(TAG, "stage=opt_cache_load_failed message=" + safeMessage(e), e);
                    deleteQuietly(optModelFile);
                    deleteQuietly(optMetaFile);
                    created = null;
                }
            }
            if (created == null) {
                boolean canCacheOpt = hasSpaceForOptModel();
                File optPart = new File(modelDir, "freococo-int8.opt.tmp.onnx");
                if (canCacheOpt) {
                    deleteQuietly(optPart);
                    try {
                        OrtSession.SessionOptions options = createBaseOptions(threads,
                                OrtSession.SessionOptions.OptLevel.ALL_OPT);
                        try {
                            options.setOptimizedModelFilePath(optPart.getAbsolutePath());
                            created = createAndValidateSession(environment, modelFile.getAbsolutePath(), options);
                        } finally {
                            options.close();
                        }
                        persistOptModel(optPart, ortVersion);
                    } catch (OrtException | RuntimeException | LinkageError e) {
                        Log.w(TAG, "stage=opt_cache_write_failed message=" + safeMessage(e), e);
                        deleteQuietly(optPart);
                        deleteQuietly(optModelFile);
                        deleteQuietly(optMetaFile);
                        created = null;
                    }
                }
                if (created == null) {
                    OrtSession.SessionOptions fallbackOptions = createBaseOptions(threads,
                            OrtSession.SessionOptions.OptLevel.ALL_OPT);
                    try {
                        created = createAndValidateSession(environment, modelFile.getAbsolutePath(), fallbackOptions);
                    } finally {
                        fallbackOptions.close();
                    }
                }
            }
            long elapsed = SystemClock.elapsedRealtime() - start;
            Log.i(TAG, "stage=model_load_complete load_ms=" + elapsed + " threads=" + threads
                    + " runtime=" + ortVersion);
            return new LoadResult(created, elapsed);
        } catch (ModelException e) {
            Log.e(TAG, "stage=model_load_error code=" + e.code + " message=" + safeMessage(e), e);
            throw e;
        } catch (OrtException | IOException | RuntimeException | LinkageError e) {
            String code = e instanceof OrtException
                    ? "ORT_LOAD_" + ((OrtException) e).getCode().name()
                    : "MODEL_LOAD_" + e.getClass().getSimpleName();
            Log.e(TAG, "stage=model_load_error code=" + code + " message=" + safeMessage(e), e);
            throw new ModelException(code, -45, safeMessage(e), e);
        }
    }

    private static OrtSession.SessionOptions createBaseOptions(int threads,
            OrtSession.SessionOptions.OptLevel optLevel) throws OrtException {
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(threads);
        options.setInterOpNumThreads(1);
        options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
        options.setOptimizationLevel(optLevel);
        return options;
    }

    private static OrtSession createAndValidateSession(OrtEnvironment env, String path,
            OrtSession.SessionOptions options) throws OrtException, ModelException {
        OrtSession created = env.createSession(path, options);
        if (!created.getInputNames().contains("audio") || !created.getOutputNames().contains("ids")) {
            created.close();
            throw new ModelException("MODEL_IO_MISMATCH", -44,
                    "Model input/output names do not match audio and ids.");
        }
        return created;
    }

    private boolean hasSpaceForOptModel() {
        try {
            long available = new StatFs(modelDir.getAbsolutePath()).getAvailableBytes();
            return available >= EXPECTED_MODEL_SIZE + STORAGE_HEADROOM;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean hasValidOptModel(String ortVersion) {
        if (!optModelFile.isFile() || optModelFile.length() <= 0L || !optMetaFile.isFile()) return false;
        try {
            return optMetaContents(ortVersion, optModelFile.length()).equals(readText(optMetaFile));
        } catch (IOException e) {
            return false;
        }
    }

    private void persistOptModel(File optPart, String ortVersion) {
        if (!optPart.isFile() || optPart.length() <= 0L) {
            deleteQuietly(optPart);
            return;
        }
        deleteQuietly(optModelFile);
        if (!optPart.renameTo(optModelFile)) {
            deleteQuietly(optPart);
            return;
        }
        File metaPart = new File(modelDir, ".opt-meta.tmp");
        try (FileOutputStream output = new FileOutputStream(metaPart, false)) {
            output.write(optMetaContents(ortVersion, optModelFile.length()).getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        } catch (IOException e) {
            deleteQuietly(optModelFile);
            deleteQuietly(metaPart);
            return;
        }
        deleteQuietly(optMetaFile);
        if (!metaPart.renameTo(optMetaFile)) {
            deleteQuietly(optModelFile);
            deleteQuietly(metaPart);
            return;
        }
        Log.i(TAG, "stage=opt_cache_saved opt_bytes=" + optModelFile.length());
    }

    private static String optMetaContents(String ortVersion, long optBytes) {
        return "version=" + MODEL_VERSION + "\nsha256=" + EXPECTED_MODEL_SHA256
                + "\nort=" + ortVersion + "\nsize=" + optBytes + "\n";
    }

    private String decode(Object output) throws ModelException {
        long[] ids;
        if (output instanceof long[][]) {
            long[][] matrix = (long[][]) output;
            ids = matrix.length == 0 ? new long[0] : matrix[0];
        } else if (output instanceof long[]) {
            ids = (long[]) output;
        } else {
            throw new ModelException("MODEL_OUTPUT_TYPE", -47,
                    "Expected int64 CTC output; got " + (output == null ? "null" : output.getClass().getName()) + ".");
        }
        String[] tokens = idToToken;
        if (tokens == null) throw new ModelException("VOCAB_NOT_LOADED", -48, "Vocabulary is not loaded.");
        StringBuilder text = new StringBuilder();
        long previous = Long.MIN_VALUE;
        for (long id : ids) {
            if (id == 0L) {
                previous = 0L;
                continue;
            }
            if (id == previous) continue;
            previous = id;
            if (id < 0L || id >= tokens.length) continue;
            String token = tokens[(int) id];
            if (token == null || token.isEmpty() || token.startsWith("<")) continue;
            if (text.length() > 0) text.append(' ');
            text.append(token);
        }
        return normalizeDecodedText(text.toString());
    }

    static String normalizeDecodedText(String text) {
        if (text == null || text.isEmpty()) return "";
        String cleaned = text.replace("\u200B", "").replace("\uFEFF", "");
        String normalized = Normalizer.normalize(cleaned, Normalizer.Form.NFC)
                .replaceAll("\\s+", " ").trim();
        if (!MYANMAR_CHAR_CHECK.matcher(normalized).find()) return normalized;
        normalized = MYANMAR_INTER_SPACE.matcher(normalized).replaceAll("");
        normalized = MYANMAR_PUNCT_SPACE.matcher(normalized).replaceAll("");
        normalized = ZERO_AS_WA.matcher(normalized).replaceAll("\u101D");
        normalized = SEVEN_AS_RA.matcher(normalized).replaceAll("\u101B");
        normalized = U_II_TO_UU.matcher(normalized).replaceAll("\u1026");
        normalized = U_ASAT_TO_NYA.matcher(normalized).replaceAll("\u1009\u103A");
        normalized = U_AA_TO_NYA.matcher(normalized).replaceAll("\u1009\u102C");
        normalized = MEDIAL_BEFORE_SIGNS.matcher(normalized).replaceAll("$2$1");
        normalized = MEDIAL_WA_ORDER.matcher(normalized).replaceAll("$2$1");
        normalized = MEDIAL_HA_ORDER.matcher(normalized).replaceAll("$2$1");
        normalized = E_BEFORE_AA_U.matcher(normalized).replaceAll("$2$1");
        normalized = I_BEFORE_U.matcher(normalized).replaceAll("$2$1");
        normalized = U_BEFORE_ANUSVARA.matcher(normalized).replaceAll("$2$1");
        normalized = DOT_BELOW_AFTER_VOWEL.matcher(normalized).replaceAll("$2$1");
        normalized = VISARGA_FINAL.matcher(normalized).replaceAll("$2$1");
        normalized = DUP_MYANMAR_MARK.matcher(normalized).replaceAll("$1");
        normalized = DUP_MYANMAR_PUNCT.matcher(normalized).replaceAll("$1");
        return Normalizer.normalize(normalized, Normalizer.Form.NFC);
    }

    private String[] readVocabulary() throws IOException, ModelException {
        String json;
        try (InputStream input = appContext.getAssets().open("myanmar_offline_vocab.json");
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            json = new String(output.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IOException("Unable to read the bundled vocabulary: " + safeMessage(e), e);
        }
        org.json.JSONObject object;
        try {
            object = new org.json.JSONObject(json);
        } catch (org.json.JSONException e) {
            throw new ModelException("VOCAB_JSON_INVALID", -49, "Bundled vocabulary JSON is invalid.", e);
        }
        String[] tokens = new String[object.length()];
        boolean[] seen = new boolean[object.length()];
        Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String token = keys.next();
            int id;
            try {
                id = object.getInt(token);
            } catch (org.json.JSONException e) {
                throw new ModelException("VOCAB_ID_INVALID", -50, "Vocabulary contains a non-integer token ID.", e);
            }
            if (id < 0 || id >= tokens.length || seen[id]) {
                throw new ModelException("VOCAB_ID_RANGE", -51, "Vocabulary IDs are not a unique contiguous range.");
            }
            tokens[id] = token;
            seen[id] = true;
        }
        for (boolean value : seen) {
            if (!value) throw new ModelException("VOCAB_ID_GAP", -52, "Vocabulary has a missing token ID.");
        }
        Log.i(TAG, "stage=vocab_loaded entries=" + tokens.length + " unicode=nfc_preserved");
        return tokens;
    }

    private String markerContents(File file) {
        return "version=" + MODEL_VERSION + "\nsha256=" + EXPECTED_MODEL_SHA256 + "\nsize="
                + EXPECTED_MODEL_SIZE + "\nlastModified=" + file.lastModified() + "\n";
    }

    private boolean hasVerifiedModel() {
        if (!modelFile.isFile() || modelFile.length() != EXPECTED_MODEL_SIZE || !markerFile.isFile()) return false;
        try {
            return markerContents(modelFile).equals(readText(markerFile));
        } catch (IOException e) {
            return false;
        }
    }

    private String readText(File file) throws IOException {
        try (FileInputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static MessageDigest newSha256() throws ModelException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new ModelException("SHA256_UNAVAILABLE", -53, "SHA-256 is not available on this device.", e);
        }
    }

    private static String toHex(byte[] data) {
        StringBuilder out = new StringBuilder(data.length * 2);
        for (byte value : data) out.append(String.format(Locale.US, "%02x", value & 0xff));
        return out.toString();
    }

    private void handleDeferredRemoveLocked() {
        try {
            deleteModelFilesLocked();
        } catch (ModelException e) {
            Log.e(TAG, "stage=deferred_model_remove_error code=" + e.code + " message=" + safeMessage(e), e);
        }
        removePending = false;
        verifiedInMemory = false;
    }

    private void finishRun() {
        OrtSession toClose = null;
        synchronized (lock) {
            busy = false;
            if (removePending) {
                cancelIdleReleaseLocked();
                toClose = session;
                session = null;
                loadedThreads = 0;
                handleDeferredRemoveLocked();
                releasePending = false;
            } else if (releasePending) {
                cancelIdleReleaseLocked();
                toClose = session;
                session = null;
                loadedThreads = 0;
                releasePending = false;
            } else {
                scheduleIdleReleaseLocked();
            }
            lock.notifyAll();
        }
        closeSessionQuietly(toClose);
    }

    private void releaseForIdle() {
        OrtSession toClose;
        synchronized (lock) {
            idleTask = null;
            if (busy || loading) {
                releasePending = true;
                Log.i(TAG, "stage=release_deferred reason=idle_during_operation");
                return;
            }
            if (session == null) return;
            toClose = session;
            session = null;
            loadedThreads = 0;
            Log.i(TAG, "stage=model_released reason=idle_150s");
        }
        closeSessionQuietly(toClose);
    }

    private void scheduleIdleReleaseLocked() {
        cancelIdleReleaseLocked();
        idleTask = idleExecutor.schedule(this::releaseForIdle, IDLE_RELEASE_MS, TimeUnit.MILLISECONDS);
    }

    private void cancelIdleReleaseLocked() {
        if (idleTask != null) {
            idleTask.cancel(false);
            idleTask = null;
        }
    }

    private static void closeSessionQuietly(OrtSession target) {
        if (target == null) return;
        try {
            target.close();
        } catch (OrtException e) {
            Log.e(TAG, "stage=session_close_error message=" + safeMessage(e), e);
        }
    }

    private void deleteModelFilesLocked() throws ModelException {
        File[] files = modelDir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (!file.delete() && file.exists()) {
                throw new ModelException("MODEL_DELETE_FAILED", -54, "Unable to remove " + file.getName() + ".");
            }
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) file.delete();
    }

    private static String safeMessage(Throwable error) {
        String message = error == null ? null : error.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return error == null ? "Unknown error" : error.getClass().getSimpleName();
        }
        return message.replace('\n', ' ').replace('\r', ' ').trim();
    }
}

