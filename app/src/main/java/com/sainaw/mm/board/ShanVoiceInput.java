package com.sainaw.mm.board;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import android.view.inputmethod.InputConnection;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

final class ShanVoiceInput {
    private static final String TAG = "ShanVoiceInput";
    // Set to false for final release once offline STT is confirmed working.
    private static final boolean DEBUG_ON_PHONE = true;
    private static final boolean OFFLINE_FIRST = true;
    // 0 = tinyasr default (beam width 4); 1 = greedy (fastest)
    private static final int OFFLINE_BEAM = 0;

    // After deploying the Cloudflare Worker, switch ENDPOINTS to:
    // "https://stt.myanmarreader.online/transcribe",
    // "https://myandev-myantts.hf.space/transcribe"
    static final String[] ENDPOINTS = {
            "https://myandev-myantts.hf.space/transcribe"
    };

    private static final long CONNECT_TIMEOUT_SECONDS = 12L;
    private static final long REQUEST_TIMEOUT_SECONDS = 60L;
    private static final long UPLOAD_DEADLINE_MS = 80_000L;
    private static final int MAX_RESPONSE_BYTES = 65_536;

    private static final int RATE = 16000;
    private static final int MAX_PCM_BYTES = RATE * 2 * 30;
    private static final int[] SHAN_SOURCES = {
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
    };

    private static final Object CLIENT_LOCK = new Object();
    private static volatile OkHttpClient sharedClient;

    private static final EventListener HEADERS_LISTENER = new EventListener() {
        @Override
        public void requestHeadersStart(Call call) {
            AtomicBoolean flag = call.request().tag(AtomicBoolean.class);
            if (flag != null) {
                flag.set(true);
            }
        }
    };

    private static OkHttpClient getHttpClient() {
        OkHttpClient current = sharedClient;
        if (current != null) return current;
        synchronized (CLIENT_LOCK) {
            if (sharedClient == null) {
                sharedClient = new OkHttpClient.Builder()
                        .dns(ShanVoiceDns.create())
                        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .readTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .writeTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .retryOnConnectionFailure(false)
                        .eventListenerFactory(call -> HEADERS_LISTENER)
                        .build();
            }
            return sharedClient;
        }
    }

    private enum State { IDLE, STARTING, RECORDING, STOPPING, UPLOADING }

    private final SaiNawKeyboardService service;
    private final ShanVoiceBells bells;
    private final ShanOfflineEngine offlineEngine;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService audioWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService audioStopper = Executors.newSingleThreadExecutor();
    private final Object recorderLock = new Object();

    private volatile boolean openingMicrophone;
    private volatile int generation;
    private volatile boolean recording;
    private volatile ShanMicrophone recorder;
    private volatile Call activeCall;
    private volatile String activeLanguageCode = "shn";
    private volatile String debugStage = "idle";
    private State state = State.IDLE;
    private boolean visible;
    private boolean destroyed;
    private Runnable deadline;

    ShanVoiceInput(SaiNawKeyboardService service, ShanVoiceBells bells) {
        this.service = service;
        this.bells = bells;
        this.offlineEngine = new ShanOfflineEngine(service);
    }

    private static boolean isOfflineShanLanguage(String langCode) {
        if (langCode == null || langCode.isEmpty()) return true;
        String lower = langCode.toLowerCase(Locale.ROOT);
        return "shn".equals(lower) || lower.startsWith("shn-") || lower.startsWith("shn_");
    }

    private void maybeWarmUpOffline() {
        if (OFFLINE_FIRST && !destroyed && isOfflineShanLanguage(activeLanguageCode)
                && KeyboardUtils.isUserUnlocked(service)) {
            offlineEngine.warmUpAsync();
        }
    }

    private void reportDebugError(final String stage, final String detail,
                                  final boolean commitToField, final int token) {
        if (!DEBUG_ON_PHONE || destroyed) return;
        Runnable r = () -> {
            if (destroyed || (token >= 0 && generation != token)) return;
            reportDebugErrorOnMain(stage, detail, commitToField);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else main.post(r);
    }

    private void reportDebugErrorOnMain(String stage, String detail, boolean commitToField) {
        if (!DEBUG_ON_PHONE || destroyed) return;
        String safeDetail = (detail == null || detail.trim().isEmpty()) ? "(empty)" : detail.trim();
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
        final String full = "[SN-STT " + ts + " " + stage + "] " + safeDetail;
        String toastText = full.length() > 160 ? full.substring(0, 157) + "..." : full;

        Log.e(TAG, full);
        appendDebugFileAsync(full);

        try {
            ClipboardManager cm = (ClipboardManager) service.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("SN STT Debug", full));
            }
        } catch (Throwable ignored) { }

        try {
            Toast.makeText(service.getApplicationContext(), toastText, Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) { }

        if (commitToField) {
            try {
                InputConnection ic = service.getCurrentInputConnection();
                if (ic != null) {
                    ic.commitText(full + "\n", 1);
                }
            } catch (Throwable ignored) { }
        }
    }

    private void appendDebugFileAsync(final String line) {
        final Context ctx = service.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                File dir = ctx.getExternalFilesDir(null);
                if (dir == null) return;
                File f = new File(dir, "shan_stt_debug.txt");
                boolean append = f.exists() && f.length() < 32_768L;
                try (FileOutputStream fos = new FileOutputStream(f, append)) {
                    fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
            } catch (Throwable ignored) { }
        }, "ShanSttDebugLog");
        t.setDaemon(true);
        t.start();
    }

    void setAvailable(boolean available) {
        if (visible && !available) cancel();
        visible = available;
        if (available) maybeWarmUpOffline();
    }

    void setLanguageCode(String langCode) {
        this.activeLanguageCode = (langCode != null && !langCode.isEmpty()) ? langCode : "shn";
        if (visible) maybeWarmUpOffline();
    }

    boolean isCapturePending() {
        return state != State.IDLE || recording || openingMicrophone || recorder != null;
    }

    void toggle() {
        if (destroyed || !visible) return;
        if (state == State.RECORDING) { stopRecording(); return; }
        if (state == State.STARTING) { cancel(); return; }
        if (state != State.IDLE) cancel();

        if (!KeyboardUtils.ensureRecordAudioPermission(service)) {
            reportDebugErrorOnMain("toggle-no-perm", "RECORD_AUDIO permission missing", false);
            return;
        }

        if (recorder != null || openingMicrophone) {
            ShanMicrophone stale = recorder;
            if (stale != null) closeRecorder(stale);
            openingMicrophone = false;
        }
        final int token = ++generation;
        int settleMillis = service.prepareShanVoiceCapture();
        state = State.STARTING;
        debugStage = "starting";

        main.postDelayed(() -> {
            if (!destroyed && visible && generation == token && state == State.STARTING) {
                bells.start(() -> {
                    if (!destroyed && visible && generation == token && state == State.STARTING) {
                        startRecording(token);
                    }
                });
            }
        }, settleMillis);
    }

    private void fail() {
        state = State.IDLE;
        debugStage = "idle";
        if (recorder == null && !openingMicrophone) bells.error();
    }

    private void startRecording(int token) {
        if (!KeyboardUtils.isUserUnlocked(service)) {
            reportDebugErrorOnMain("start-locked", "Device is locked / Direct Boot", false);
            fail();
            return;
        }
        if (service.getCurrentInputConnection() == null) {
            reportDebugErrorOnMain("start-no-ic", "No active InputConnection", false);
            fail();
            return;
        }
        if (!KeyboardUtils.ensureRecordAudioPermission(service)) {
            reportDebugErrorOnMain("start-no-perm", "RECORD_AUDIO permission missing", false);
            fail();
            return;
        }
        maybeWarmUpOffline();
        recording = true;
        openingMicrophone = true;
        state = State.RECORDING;
        debugStage = "recording-open";
        audioWorker.execute(() -> openAndCapture(token));
    }

    private void openAndCapture(int token) {
        ShanMicrophone local = null;
        ShanStreamingOpus encoder = null;
        boolean openFailed = false;
        String openErrMsg = null;
        boolean openingComplete = false;
        boolean handedToCapture = false;
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (RuntimeException ignored) { }

        try {
            if (!recording || generation != token) return;
            try {
                encoder = ShanStreamingOpus.open(service, RATE);
            } catch (Exception | LinkageError unavailable) { }

            synchronized (recorderLock) {
                if (!recording || generation != token) return;
                local = ShanMicrophone.open(RATE, SHAN_SOURCES, RATE * 2, true);
                recorder = local;
                if (generation != token) return;
                local.start();
            }
            openingMicrophone = false;
            openingComplete = true;
            handedToCapture = true;
            debugStage = "capturing";
            capture(local, token, encoder);
            encoder = null;
            local = null;
        } catch (Exception e) {
            openFailed = true;
            openErrMsg = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            if (encoder != null) encoder.close();
            if (local != null) closeRecorder(local);
            if (!openingComplete) openingMicrophone = false;
            final boolean error = openFailed;
            final String errText = openErrMsg;
            final boolean noCapture = !handedToCapture;
            main.post(() -> {
                if (!destroyed && generation == token && (error || (noCapture && state == State.STOPPING))) {
                    if (error) {
                        reportDebugErrorOnMain("mic-open-err", errText != null ? errText : "unknown", true);
                    }
                    recording = false;
                    fail();
                }
            });
        }
    }

    private void closeRecorder(ShanMicrophone local) {
        synchronized (recorderLock) {
            try { local.stop(); } catch (Exception ignored) { }
            try { local.release(); } catch (Exception ignored) { }
            if (recorder == local) recorder = null;
        }
    }

    private void capture(ShanMicrophone capture, int token, ShanStreamingOpus encoder) {
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        boolean failed = false;
        String failReason = null;

        long startTime = System.currentTimeMillis();
        long lastVoiceTime = startTime;
        boolean speechDetected = false;
        final int maxSilenceAfterSpeechMs = 500;
        final int maxInitialSilenceMs = 4500;

        final float alpha = 0.967f;
        float prevInput = 0f;
        float prevOutput = 0f;
        double noiseFloorRms = 180.0;
        double maxRms = 0.0;
        double lastThreshold = 240.0;
        int calibrationChunks = 0;
        int chunksRead = 0;

        try {
            byte[] chunk = new byte[640];
            while (recording && generation == token && pcm.size() < MAX_PCM_BYTES) {
                int n = capture.read(chunk, 0, Math.min(chunk.length, MAX_PCM_BYTES - pcm.size()));
                if (n > 0 && generation == token) {
                    chunksRead++;
                    int sampleCount = n / 2;
                    double sumSquares = 0.0;

                    for (int i = 0; i < sampleCount; i++) {
                        int idx = i * 2;
                        short rawSample = (short) ((chunk[idx] & 0xFF) | (chunk[idx + 1] << 8));
                        float filtered = alpha * (prevOutput + rawSample - prevInput);
                        prevInput = rawSample;
                        prevOutput = filtered;

                        int cleanSample = Math.max(-32768, Math.min(32767, Math.round(filtered)));
                        if (Math.abs(cleanSample) < 90) cleanSample = 0;
                        chunk[idx] = (byte) (cleanSample & 0xFF);
                        chunk[idx + 1] = (byte) ((cleanSample >> 8) & 0xFF);
                        sumSquares += (double) cleanSample * cleanSample;
                    }

                    double rms = sampleCount > 0 ? Math.sqrt(sumSquares / sampleCount) : 0.0;
                    if (rms > maxRms) maxRms = rms;
                    if (calibrationChunks < 6) {
                        noiseFloorRms = (noiseFloorRms * calibrationChunks + Math.min(rms, 600.0))
                                / (calibrationChunks + 1);
                        calibrationChunks++;
                    }

                    double dynamicThreshold = Math.max(240.0, noiseFloorRms * 2.2);
                    lastThreshold = dynamicThreshold;
                    long now = System.currentTimeMillis();
                    if (rms > dynamicThreshold) {
                        speechDetected = true;
                        lastVoiceTime = now;
                    } else {
                        if (!speechDetected && calibrationChunks >= 6) {
                            noiseFloorRms = noiseFloorRms * 0.92 + Math.min(rms, 500.0) * 0.08;
                        }
                        if ((speechDetected && (now - lastVoiceTime) >= maxSilenceAfterSpeechMs)
                                || (!speechDetected && (now - startTime) >= maxInitialSilenceMs)) {
                            recording = false;
                            main.post(this::stopMicrophone);
                            break;
                        }
                    }

                    pcm.write(chunk, 0, n);
                    if (encoder != null) {
                        try {
                            encoder.write(chunk, 0, n);
                        } catch (Exception | LinkageError unsupported) {
                            encoder.close();
                            encoder = null;
                        }
                    }
                } else if (recording && generation == token) {
                    failed = true;
                    failReason = "micRead=" + n + " chunks=" + chunksRead + " bytes=" + pcm.size();
                    break;
                } else {
                    break;
                }
            }
        } catch (Exception e) {
            failed = generation == token && recording;
            failReason = "micException=" + e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            recording = false;
            closeRecorder(capture);
        }

        final long captureMs = System.currentTimeMillis() - startTime;
        final int totalBytes = pcm.size();
        final boolean hadSpeech = speechDetected;
        final int peakRmsInt = (int) Math.round(maxRms);
        final int thrInt = (int) Math.round(lastThreshold);
        final int floorInt = (int) Math.round(noiseFloorRms);
        final int totalChunks = chunksRead;

        ShanVoiceAudio payload = null;
        byte[] offlinePcm = null;
        final String langCode = activeLanguageCode;
        try {
            if (!failed && speechDetected && generation == token && KeyboardUtils.isUserUnlocked(service)) {
                byte[] samples = normalizePcmLevel(pcm.toByteArray());
                byte[] ogg = null;
                if (encoder != null) {
                    try { ogg = encoder.finish(); } catch (Exception | LinkageError unavailable) { }
                }
                payload = ShanVoiceAudio.completed(samples, RATE, ogg);
                offlinePcm = samples;
            }
        } catch (IllegalArgumentException e) {
            failed = true;
            failReason = "payloadArgErr=" + e.getMessage();
        } finally {
            if (encoder != null) encoder.close();
        }

        if (payload != null && generation == token) {
            upload(offlinePcm, payload, token, langCode);
        } else {
            final boolean error = failed;
            final String reason = failReason;
            main.post(() -> {
                if (destroyed || generation != token) return;
                if (error || state == State.STOPPING || state == State.RECORDING) {
                    String stage;
                    String detail;
                    if (error) {
                        stage = "capture-err";
                        detail = (reason != null ? reason : "unknown") + " elapsed=" + captureMs + "ms";
                    } else if (!hadSpeech) {
                        stage = "no-speech";
                        detail = "chunks=" + totalChunks + " bytes=" + totalBytes
                                + " maxRms=" + peakRmsInt + " thr=" + thrInt
                                + " floor=" + floorInt + " elapsed=" + captureMs + "ms";
                    } else {
                        stage = "payload-null";
                        detail = "unlocked=" + KeyboardUtils.isUserUnlocked(service)
                                + " bytes=" + totalBytes + " elapsed=" + captureMs + "ms";
                    }
                    reportDebugErrorOnMain(stage, detail, true);
                    fail();
                }
            });
        }
    }

    private static byte[] normalizePcmLevel(byte[] samples) {
        if (samples == null || samples.length < 4) return samples;
        int peak = 0;
        for (int i = 0; i < samples.length - 1; i += 2) {
            int val = Math.abs((short) ((samples[i] & 0xFF) | (samples[i + 1] << 8)));
            if (val > peak) peak = val;
        }
        if (peak > 400 && peak < 24000) {
            float gain = Math.min(3.5f, 26000.0f / peak);
            byte[] normalized = new byte[samples.length];
            for (int i = 0; i < samples.length - 1; i += 2) {
                short raw = (short) ((samples[i] & 0xFF) | (samples[i + 1] << 8));
                int boosted = Math.max(-32768, Math.min(32767, Math.round(raw * gain)));
                normalized[i] = (byte) (boosted & 0xFF);
                normalized[i + 1] = (byte) ((boosted >> 8) & 0xFF);
            }
            return normalized;
        }
        return samples;
    }

    private void stopRecording() {
        recording = false;
        state = State.STOPPING;
        stopMicrophone();
    }

    private void stopMicrophone() {
        final ShanMicrophone expected = recorder;
        audioStopper.execute(() -> {
            synchronized (recorderLock) {
                ShanMicrophone local = recorder == expected ? expected : null;
                if (local != null) try { local.stop(); } catch (Exception ignored) { }
            }
        });
    }

    private void upload(byte[] offlinePcm, ShanVoiceAudio encoded, int token, String langCode) {
        if (generation != token || !KeyboardUtils.isUserUnlocked(service)) {
            Runnable abort = () -> { if (!destroyed && generation == token) cancel(); };
            if (Looper.myLooper() == Looper.getMainLooper()) abort.run();
            else main.post(abort);
            return;
        }
        Runnable updateState = () -> {
            if (destroyed || generation != token) return;
            state = State.UPLOADING;
            debugStage = "queued";
            deadline = () -> {
                if (!destroyed && generation == token && state == State.UPLOADING) {
                    reportDebugErrorOnMain("timeout-80s",
                            "stage=" + debugStage + " lang=" + activeLanguageCode
                                    + " native=" + ShanOfflineEngine.isNativeAvailable(), true);
                    cancel();
                    fail();
                }
            };
            main.postDelayed(deadline, UPLOAD_DEADLINE_MS);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) updateState.run();
        else main.post(updateState);

        try {
            worker.execute(() -> executeUpload(offlinePcm, encoded, token, langCode));
        } catch (RejectedExecutionException shuttingDown) {
            reportDebugError("worker-rejected", shuttingDown.getMessage(), true, token);
        }
    }

    private void executeUpload(byte[] offlinePcm, ShanVoiceAudio encoded, int token, String langCode) {
        if (generation != token || destroyed || !KeyboardUtils.isUserUnlocked(service)) return;

        String offlineNote = "offline=skipped(lang=" + langCode + ")";

        if (OFFLINE_FIRST && offlinePcm != null && offlinePcm.length >= 2 && isOfflineShanLanguage(langCode)) {
            if (!ShanOfflineEngine.isNativeAvailable()) {
                offlineNote = "nativeUnavailable=" + ShanOfflineEngine.getNativeLoadError();
                Log.w(TAG, offlineNote + "; falling back online");
            } else {
                debugStage = "offline-transcribe(bytes=" + offlinePcm.length + ")";
                ShanOfflineEngine.Result result = offlineEngine.transcribePcm16Le(
                        offlinePcm, offlinePcm.length, OFFLINE_BEAM);
                if (generation != token || destroyed) return;

                if (result.ok) {
                    String shanText = result.text != null ? result.text.trim() : "";
                    if (!shanText.isEmpty()) {
                        Log.i(TAG, "Offline OK (" + result.elapsedMs + " ms, seg=" + result.segments
                                + ", beam=" + OFFLINE_BEAM + ") rawThai=\"" + result.rawThai
                                + "\" -> shan=\"" + shanText + "\"");
                        postTranscriptSuccess(token, shanText + " ",
                                "offlineOK ms=" + result.elapsedMs + " seg=" + result.segments);
                    } else {
                        String emptyDetail = "lang=" + langCode + " ms=" + result.elapsedMs
                                + " beam=" + OFFLINE_BEAM + " seg=" + result.segments
                                + " bytes=" + offlinePcm.length + " rawThai=\"" + result.rawThai + "\"";
                        Log.i(TAG, "Offline empty: " + emptyDetail);
                        reportDebugError("offline-empty", emptyDetail, true, token);
                        postUploadFailure(token);
                    }
                    return;
                }
                offlineNote = "offlineErr(" + result.elapsedMs + "ms)=" + result.error;
                Log.w(TAG, offlineNote + "; falling back online");
            }
        }

        executeHttpUpload(encoded, token, langCode, offlineNote);
    }

    private void executeHttpUpload(ShanVoiceAudio encoded, int token, String langCode, String offlineNote) {
        RequestBody fileBody = RequestBody.create(encoded.bytes, MediaType.parse(encoded.mime));
        RequestBody multipartBody = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("language", langCode)
                .addFormDataPart("file", encoded.filename, fileBody)
                .build();

        OkHttpClient client = getHttpClient();
        StringBuilder onlineErrs = new StringBuilder();

        for (int i = 0; i < ENDPOINTS.length; i++) {
            if (generation != token || destroyed || !KeyboardUtils.isUserUnlocked(service)) return;

            debugStage = "online-http[" + i + "]";
            AtomicBoolean headersStarted = new AtomicBoolean(false);
            Request request = new Request.Builder()
                    .url(ENDPOINTS[i])
                    .header("Accept", "application/json")
                    .post(multipartBody)
                    .tag(AtomicBoolean.class, headersStarted)
                    .build();

            Call call = client.newCall(request);
            activeCall = call;
            try (Response response = call.execute()) {
                if (generation != token || destroyed) return;
                if (!response.isSuccessful()) {
                    throw new IOException("HTTP " + response.code());
                }

                ResponseBody body = response.body();
                if (body == null) {
                    throw new IOException("Empty response body");
                }

                String jsonText = readBoundedUtf8(body.byteStream(), token);
                if (jsonText == null) return;

                Object value = new JSONObject(jsonText).opt("text");
                if (!(value instanceof String) || ((String) value).trim().isEmpty()) {
                    throw new IOException("Empty text in JSON: "
                            + (jsonText.length() > 100 ? jsonText.substring(0, 100) : jsonText));
                }

                String rawText = ((String) value).trim();
                Log.i(TAG, "Online fallback OK (" + ENDPOINTS[i] + ") text=\"" + rawText + "\"");
                postTranscriptSuccess(token, rawText + " ",
                        "onlineOK endpoint=" + ENDPOINTS[i] + " | " + offlineNote);
                return;
            } catch (IOException e) {
                if (generation != token || destroyed) return;
                String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
                if (onlineErrs.length() > 0) onlineErrs.append("; ");
                onlineErrs.append(ENDPOINTS[i]).append("->").append(msg);
                Log.w(TAG, "Online failed (" + ENDPOINTS[i] + "): " + msg);
                if (!headersStarted.get() && i < ENDPOINTS.length - 1) {
                    continue;
                }
                reportDebugError("stt-fail",
                        "lang=" + langCode + " | " + offlineNote + " | online=" + onlineErrs, true, token);
                postUploadFailure(token);
                return;
            } catch (Exception e) {
                if (generation != token || destroyed) return;
                String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
                if (onlineErrs.length() > 0) onlineErrs.append("; ");
                onlineErrs.append(ENDPOINTS[i]).append("->").append(msg);
                Log.w(TAG, "Online parse error (" + ENDPOINTS[i] + "): " + msg);
                reportDebugError("stt-fail",
                        "lang=" + langCode + " | " + offlineNote + " | online=" + onlineErrs, true, token);
                postUploadFailure(token);
                return;
            } finally {
                if (activeCall == call) activeCall = null;
            }
        }
    }

    private String readBoundedUtf8(InputStream in, int token) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (generation != token || destroyed) return null;
            if (body.size() + n > MAX_RESPONSE_BYTES) {
                throw new IOException("Response too large");
            }
            body.write(buffer, 0, n);
        }
        return new String(body.toByteArray(), StandardCharsets.UTF_8);
    }

    private void postTranscriptSuccess(int token, final String text, final String debugInfo) {
        main.post(() -> {
            if (destroyed || generation != token || state != State.UPLOADING) return;
            clearDeadline();
            if (service.commitShanTranscript(text)) {
                cancel();
                bells.success();
            } else {
                reportDebugErrorOnMain("commit-false",
                        debugInfo + " textLen=" + text.length(), true);
                fail();
            }
        });
    }

    private void postUploadFailure(int token) {
        main.post(() -> {
            if (destroyed || generation != token || state != State.UPLOADING) return;
            clearDeadline();
            fail();
        });
    }

    private void clearDeadline() {
        if (deadline != null) {
            main.removeCallbacks(deadline);
            deadline = null;
        }
    }

    void cancel() {
        if (destroyed) return;
        ++generation;
        recording = false;
        clearDeadline();
        bells.cancelPending();
        stopMicrophone();
        Call call = activeCall;
        if (call != null) {
            new Thread(call::cancel, "ShanVoiceCancel").start();
        }
        state = State.IDLE;
        debugStage = "idle";
    }

    void destroy() {
        if (destroyed) return;
        cancel();
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        audioWorker.shutdown();
        audioStopper.shutdown();
        offlineEngine.close();
    }
}
