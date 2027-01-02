package com.sainaw.mm.board;

import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

final class ShanVoiceInput {
    private static final String TAG = "ShanVoiceInput";
    // 1 = greedy (fastest); 0 = tinyasr default (beam width 4)
    private static final int OFFLINE_BEAM = 1;
    private static final long TRANSCRIBE_DEADLINE_MS = 45_000L;

    private static final int RATE = 16000;
    private static final int MAX_PCM_BYTES = RATE * 2 * 30;
    private static final int[] SHAN_SOURCES = {
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
    };

    private enum State { IDLE, STARTING, RECORDING, STOPPING, TRANSCRIBING }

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
    private volatile String activeLanguageCode = "shn";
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
        if (!destroyed && isOfflineShanLanguage(activeLanguageCode)
                && KeyboardUtils.isUserUnlocked(service)) {
            offlineEngine.warmUpAsync();
        }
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

        if (!KeyboardUtils.ensureRecordAudioPermission(service)) return;

        if (recorder != null || openingMicrophone) {
            ShanMicrophone stale = recorder;
            if (stale != null) closeRecorder(stale);
            openingMicrophone = false;
        }
        final int token = ++generation;
        int settleMillis = service.prepareShanVoiceCapture();
        state = State.STARTING;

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
        if (recorder == null && !openingMicrophone) bells.error();
    }

    private void startRecording(int token) {
        if (!KeyboardUtils.isUserUnlocked(service)
                || service.getCurrentInputConnection() == null
                || !KeyboardUtils.ensureRecordAudioPermission(service)) {
            fail();
            return;
        }
        maybeWarmUpOffline();
        recording = true;
        openingMicrophone = true;
        state = State.RECORDING;
        audioWorker.execute(() -> openAndCapture(token));
    }

    private void openAndCapture(int token) {
        ShanMicrophone local = null;
        boolean openFailed = false;
        boolean openingComplete = false;
        boolean handedToCapture = false;
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (RuntimeException ignored) { }

        try {
            if (!recording || generation != token) return;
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
            capture(local, token);
            local = null;
        } catch (Exception e) {
            openFailed = true;
        } finally {
            if (local != null) closeRecorder(local);
            if (!openingComplete) openingMicrophone = false;
            final boolean error = openFailed;
            final boolean noCapture = !handedToCapture;
            main.post(() -> {
                if (!destroyed && generation == token && (error || (noCapture && state == State.STOPPING))) {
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

    private void capture(ShanMicrophone capture, int token) {
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        boolean failed = false;

        long startTime = System.currentTimeMillis();
        long lastVoiceTime = startTime;
        boolean speechDetected = false;
        final int maxSilenceAfterSpeechMs = 500;
        final int maxInitialSilenceMs = 4500;

        final float alpha = 0.967f;
        float prevInput = 0f;
        float prevOutput = 0f;
        double noiseFloorRms = 180.0;
        int calibrationChunks = 0;

        try {
            byte[] chunk = new byte[640];
            while (recording && generation == token && pcm.size() < MAX_PCM_BYTES) {
                int n = capture.read(chunk, 0, Math.min(chunk.length, MAX_PCM_BYTES - pcm.size()));
                if (n > 0 && generation == token) {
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
                    if (calibrationChunks < 6) {
                        noiseFloorRms = (noiseFloorRms * calibrationChunks + Math.min(rms, 600.0))
                                / (calibrationChunks + 1);
                        calibrationChunks++;
                    }

                    double dynamicThreshold = Math.max(240.0, noiseFloorRms * 2.2);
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
                } else if (recording && generation == token) {
                    failed = true;
                    break;
                } else {
                    break;
                }
            }
        } catch (Exception e) {
            failed = generation == token && recording;
        } finally {
            recording = false;
            closeRecorder(capture);
        }

        byte[] offlinePcm = null;
        final String langCode = activeLanguageCode;
        if (!failed && speechDetected && generation == token && KeyboardUtils.isUserUnlocked(service)) {
            offlinePcm = pcm.toByteArray();
            normalizePcmInPlace(offlinePcm);
        }

        if (offlinePcm != null && offlinePcm.length >= 2 && generation == token) {
            transcribe(offlinePcm, token, langCode);
        } else {
            final boolean error = failed;
            main.post(() -> {
                if (destroyed || generation != token) return;
                if (error || state == State.STOPPING || state == State.RECORDING) fail();
            });
        }
    }

    private static void normalizePcmInPlace(byte[] samples) {
        if (samples == null || samples.length < 4) return;
        int peak = 0;
        for (int i = 0; i < samples.length - 1; i += 2) {
            int val = Math.abs((short) ((samples[i] & 0xFF) | (samples[i + 1] << 8)));
            if (val > peak) peak = val;
        }
        if (peak > 400 && peak < 24000) {
            float gain = Math.min(3.5f, 26000.0f / peak);
            for (int i = 0; i < samples.length - 1; i += 2) {
                short raw = (short) ((samples[i] & 0xFF) | (samples[i + 1] << 8));
                int boosted = Math.max(-32768, Math.min(32767, Math.round(raw * gain)));
                samples[i] = (byte) (boosted & 0xFF);
                samples[i + 1] = (byte) ((boosted >> 8) & 0xFF);
            }
        }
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

    private void transcribe(byte[] offlinePcm, int token, String langCode) {
        if (generation != token || !KeyboardUtils.isUserUnlocked(service)) {
            Runnable abort = () -> { if (!destroyed && generation == token) cancel(); };
            if (Looper.myLooper() == Looper.getMainLooper()) abort.run();
            else main.post(abort);
            return;
        }
        Runnable updateState = () -> {
            if (destroyed || generation != token) return;
            state = State.TRANSCRIBING;
            deadline = () -> {
                if (!destroyed && generation == token && state == State.TRANSCRIBING) {
                    cancel();
                    fail();
                }
            };
            main.postDelayed(deadline, TRANSCRIBE_DEADLINE_MS);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) updateState.run();
        else main.post(updateState);

        try {
            worker.execute(() -> executeOffline(offlinePcm, token, langCode));
        } catch (RejectedExecutionException shuttingDown) { }
    }

    private void executeOffline(byte[] offlinePcm, int token, String langCode) {
        if (generation != token || destroyed || !KeyboardUtils.isUserUnlocked(service)) return;

        if (!isOfflineShanLanguage(langCode)) {
            Log.w(TAG, "Online fallback removed; unsupported offline lang=" + langCode);
            postTranscribeFailure(token);
            return;
        }
        if (!ShanOfflineEngine.isNativeAvailable()) {
            Log.w(TAG, "Offline native unavailable: " + ShanOfflineEngine.getNativeLoadError());
            postTranscribeFailure(token);
            return;
        }

        ShanOfflineEngine.Result result = offlineEngine.transcribePcm16Le(
                offlinePcm, offlinePcm.length, OFFLINE_BEAM);
        if (generation != token || destroyed) return;

        if (result.ok) {
            String shanText = result.text != null ? result.text.trim() : "";
            if (!shanText.isEmpty()) {
                Log.i(TAG, "Offline OK (" + result.elapsedMs + " ms, seg=" + result.segments
                        + ", beam=" + OFFLINE_BEAM + ") rawThai=\"" + result.rawThai
                        + "\" -> shan=\"" + shanText + "\"");
                postTranscriptSuccess(token, shanText + " ");
                return;
            }
            Log.i(TAG, "Offline empty (" + result.elapsedMs + " ms, seg=" + result.segments
                    + ", beam=" + OFFLINE_BEAM + ")");
        } else {
            Log.w(TAG, "Offline failed (" + result.elapsedMs + " ms): " + result.error);
        }
        postTranscribeFailure(token);
    }

    private void postTranscriptSuccess(int token, final String text) {
        main.post(() -> {
            if (destroyed || generation != token || state != State.TRANSCRIBING) return;
            clearDeadline();
            if (service.commitShanTranscript(text)) {
                cancel();
                bells.success();
            } else {
                fail();
            }
        });
    }

    private void postTranscribeFailure(int token) {
        main.post(() -> {
            if (destroyed || generation != token || state != State.TRANSCRIBING) return;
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
        state = State.IDLE;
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
