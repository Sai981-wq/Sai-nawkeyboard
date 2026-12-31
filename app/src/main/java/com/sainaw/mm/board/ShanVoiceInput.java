package com.sainaw.mm.board;

import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

final class ShanVoiceInput {
    static final String ENDPOINT = "https://myandev-myantts.hf.space/transcribe";
    private static final int RATE = 16000;
    private static final int MAX_PCM_BYTES = RATE * 2 * 30;
    private static final int[] SHAN_SOURCES = {
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
    };

    private enum State { IDLE, STARTING, RECORDING, STOPPING, UPLOADING }

    private final SaiNawKeyboardService service;
    private final ShanVoiceBells bells;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService audioWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService audioStopper = Executors.newSingleThreadExecutor();
    private final Object recorderLock = new Object();

    private volatile boolean openingMicrophone;
    private volatile int generation;
    private volatile boolean recording;
    private volatile ShanMicrophone recorder;
    private volatile HttpURLConnection connection;
    private State state = State.IDLE;
    private boolean visible;
    private boolean destroyed;
    private Runnable deadline;
    private String activeLanguageCode = "shn";

    ShanVoiceInput(SaiNawKeyboardService service, ShanVoiceBells bells) {
        this.service = service;
        this.bells = bells;
    }

    void setAvailable(boolean available) {
        if (visible && !available) cancel();
        visible = available;
    }

    void setLanguageCode(String langCode) {
        this.activeLanguageCode = (langCode != null && !langCode.isEmpty()) ? langCode : "shn";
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
        recording = true;
        openingMicrophone = true;
        state = State.RECORDING;
        audioWorker.execute(() -> openAndCapture(token));
    }

    private void openAndCapture(int token) {
        ShanMicrophone local = null;
        ShanStreamingOpus encoder = null;
        boolean openFailed = false;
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
            capture(local, token, encoder);
            encoder = null;
            local = null;
        } catch (Exception e) {
            openFailed = true;
        } finally {
            if (encoder != null) encoder.close();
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

    private void capture(ShanMicrophone capture, int token, ShanStreamingOpus encoder) {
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

        ShanVoiceAudio payload = null;
        try {
            if (!failed && speechDetected && generation == token && KeyboardUtils.isUserUnlocked(service)) {
                byte[] samples = normalizePcmLevel(pcm.toByteArray());
                byte[] ogg = null;
                if (encoder != null) {
                    try { ogg = encoder.finish(); } catch (Exception | LinkageError unavailable) { }
                }
                payload = ShanVoiceAudio.completed(samples, RATE, ogg);
            }
        } catch (IllegalArgumentException e) {
            failed = true;
        } finally {
            if (encoder != null) encoder.close();
        }

        if (payload != null && generation == token) {
            upload(payload, token, activeLanguageCode);
        } else {
            final boolean error = failed;
            main.post(() -> {
                if (destroyed || generation != token) return;
                if (error || state == State.STOPPING || state == State.RECORDING) fail();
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

    private void upload(ShanVoiceAudio encoded, int token, String langCode) {
        if (generation != token || !KeyboardUtils.isUserUnlocked(service)) {
            Runnable abort = () -> { if (!destroyed && generation == token) cancel(); };
            if (Looper.myLooper() == Looper.getMainLooper()) abort.run();
            else main.post(abort);
            return;
        }
        Runnable updateState = () -> {
            if (destroyed || generation != token) return;
            state = State.UPLOADING;
            deadline = () -> {
                if (!destroyed && generation == token && state == State.UPLOADING) {
                    cancel();
                    fail();
                }
            };
            main.postDelayed(deadline, 45000);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) updateState.run();
        else main.post(updateState);

        try {
            worker.execute(() -> {
                int maxRetries = 2;
                boolean success = false;

                for (int attempt = 0; attempt <= maxRetries && !success; attempt++) {
                    if (generation != token || destroyed) return;
                    HttpURLConnection http = null;
                    boolean nonRetryable = false;
                    try {
                        http = (HttpURLConnection) new URL(ENDPOINT).openConnection();
                        connection = http;
                        http.setRequestMethod("POST");
                        http.setConnectTimeout(10000);
                        http.setReadTimeout(25000);
                        http.setInstanceFollowRedirects(true);
                        http.setDoOutput(true);

                        String boundary = "ShanVoice" + UUID.randomUUID().toString().replace("-", "");
                        byte[] payload = encoded.bytes;
                        byte[] langPart = ("--" + boundary
                                + "\r\nContent-Disposition: form-data; name=\"language\"\r\n\r\n"
                                + langCode + "\r\n").getBytes(StandardCharsets.UTF_8);
                        byte[] head = encoded.multipartHead(boundary);
                        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);

                        http.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                        http.setRequestProperty("Accept", "application/json");
                        http.setFixedLengthStreamingMode(langPart.length + head.length + payload.length + tail.length);

                        try (OutputStream out = http.getOutputStream()) {
                            if (generation != token) return;
                            out.write(langPart);
                            out.write(head);
                            for (int offset = 0; offset < payload.length; offset += 8192) {
                                if (generation != token || !KeyboardUtils.isUserUnlocked(service)) return;
                                out.write(payload, offset, Math.min(8192, payload.length - offset));
                            }
                            if (generation != token || !KeyboardUtils.isUserUnlocked(service)) return;
                            out.write(tail);
                        }

                        int code = http.getResponseCode();
                        if (code >= 400 && code < 500 && code != 408) {
                            nonRetryable = true;
                            throw new IOException("HTTP Error: " + code);
                        }
                        if (code < 200 || code >= 300) throw new IOException("HTTP Error: " + code);

                        ByteArrayOutputStream body = new ByteArrayOutputStream();
                        try (InputStream in = http.getInputStream()) {
                            byte[] buffer = new byte[4096];
                            int n;
                            while ((n = in.read(buffer)) != -1) {
                                if (generation != token) return;
                                if (body.size() + n > 65536) throw new IOException("Response too large");
                                body.write(buffer, 0, n);
                            }
                        }

                        Object value = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8)).opt("text");
                        if (!(value instanceof String) || ((String) value).trim().isEmpty()) {
                            throw new IOException("Empty text");
                        }

                        final String text = ((String) value).trim() + " ";
                        success = true;

                        main.post(() -> {
                            if (destroyed || generation != token || state != State.UPLOADING) return;
                            clearDeadline();
                            if (service.commitShanTranscript(text)) {
                                cancel();
                                bells.success();
                            } else {
                                fail();
                            }
                        });
                    } catch (Exception e) {
                        if (nonRetryable || attempt == maxRetries) {
                            main.post(() -> {
                                if (destroyed || generation != token || state != State.UPLOADING) return;
                                clearDeadline();
                                fail();
                            });
                        } else {
                            try {
                                Thread.sleep(1000);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                        }
                    } finally {
                        if (http != null) http.disconnect();
                        if (connection == http) connection = null;
                    }
                }
            });
        } catch (RejectedExecutionException shuttingDown) { }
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
        HttpURLConnection http = connection;
        if (http != null) new Thread(http::disconnect, "ShanVoiceCancel").start();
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
    }
}

