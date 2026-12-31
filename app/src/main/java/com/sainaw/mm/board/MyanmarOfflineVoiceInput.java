package com.sainaw.mm.board;

import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class MyanmarOfflineVoiceInput {
    private static final int RATE = 16000;
    private static final int BYTES_PER_SAMPLE = 2;
    private static final int FRAME_SAMPLES = 320;
    private static final int FRAME_BYTES = FRAME_SAMPLES * BYTES_PER_SAMPLE;
    private static final int FRAME_DURATION_MS = 20;
    private static final int CALIBRATION_FRAMES = 8;
    private static final int PRE_ROLL_FRAMES = 200 / FRAME_DURATION_MS;
    private static final int START_CONFIRMATION_FRAMES = 80 / FRAME_DURATION_MS;
    private static final int TRAILING_SILENCE_MS = 650;
    private static final int INITIAL_SILENCE_MS = 4000;
    private static final int MAX_DURATION_MS = 20000;
    private static final int SILENCE_PAD_SAMPLES = RATE * 240 / 1000;
    private static final int MIN_VOICED_MS = 220;
    private static final int NEAR_FIELD_RMS_FLOOR = 400;
    private static final double MIN_PEAK_RMS = 550.0;
    private static final int MAX_NOISE_FLOOR = 500;
    private static final float HIGH_PASS_ALPHA = 0.95f;
    private static final float BAND_HP_ALPHA = 0.8946f;
    private static final float BAND_LP_ALPHA = 0.5718f;
    private static final double MIN_SPEECH_BAND_RATIO = 0.35;
    private static final int[] MYANMAR_SOURCES = {
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
    };
    private static final String TAG = MyanmarOfflineRuntime.TAG;

    private enum State { IDLE, PREPARING, RECORDING, PROCESSING, DESTROYED }

    private static final class AudioCapture {
        final float[] samples;
        final double trimmedSeconds;
        final long voicedMs;
        final double averageVoicedRms;
        final double peakRms;
        final boolean droppedTooQuiet;

        AudioCapture(float[] samples, double trimmedSeconds, long voicedMs,
                     double averageVoicedRms, double peakRms, boolean droppedTooQuiet) {
            this.samples = samples;
            this.trimmedSeconds = trimmedSeconds;
            this.voicedMs = voicedMs;
            this.averageVoicedRms = averageVoicedRms;
            this.peakRms = peakRms;
            this.droppedTooQuiet = droppedTooQuiet;
        }
    }

    private final SaiNawKeyboardService service;
    private final MyanmarOfflineRuntime runtime;
    private final ShanVoiceBells bells;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService audioWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService inferenceWorker = Executors.newSingleThreadExecutor();
    private final Object stateLock = new Object();

    private volatile State state = State.IDLE;
    private volatile int generation;
    private volatile boolean recording;
    private volatile boolean openingMicrophone;
    private volatile ShanMicrophone recorder;
    private volatile boolean destroyed;

    MyanmarOfflineVoiceInput(SaiNawKeyboardService service, ShanVoiceBells bells) {
        this.service = service;
        this.runtime = MyanmarOfflineRuntime.getInstance(service);
        this.bells = bells;
    }

    boolean isActive() {
        State s = state;
        return s != State.IDLE && s != State.DESTROYED;
    }

    boolean isCapturePending() {
        if (destroyed) return false;
        return isActive() || recording || openingMicrophone || recorder != null;
    }

    void toggle() {
        if (destroyed) return;
        State s = state;
        if (s == State.RECORDING) { stopRecording(); return; }
        if (s == State.PREPARING) { cancel("Canceled"); return; }
        if (s == State.PROCESSING) {
            service.announceMyanmarOfflineStatus("Processing...");
            return;
        }
        begin();
    }

    private void begin() {
        if (!service.canUseMyanmarOfflineVoice()) {
            service.announceMyanmarOfflineStatus("Offline Myanmar is unavailable for this input field.");
            return;
        }
        if (!KeyboardUtils.ensureRecordAudioPermission(service)) {
            service.announceMyanmarOfflineStatus("Permission required");
            return;
        }
        final int token;
        synchronized (stateLock) {
            if (destroyed) return;
            token = ++generation;
            recording = false;
            state = State.PREPARING;
        }
        final long sessionStart = SystemClock.elapsedRealtime();
        final int threads = service.getMyanmarOfflineThreadCount();
        final int settleMs = service.prepareShanVoiceCapture();
        final long settleReadyAt = sessionStart + Math.max(0, settleMs);
        service.announceMyanmarOfflineStatus("Offline Myanmar ON");
        if (!runtime.isLoaded()) service.announceMyanmarOfflineStatus("Preparing model...");
        Log.i(TAG, "stage=voice_start token=" + token + " threads=" + threads + " settle_ms=" + settleMs);
        inferenceWorker.execute(() -> prepareModel(token, threads, sessionStart, settleReadyAt));
    }

    private void prepareModel(int token, int threads, long sessionStart, long settleReadyAt) {
        long loadStart = SystemClock.elapsedRealtime();
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
            long loadMs = runtime.prepare(threads);
            Log.i(TAG, "stage=ready_for_capture token=" + token + " load_ms=" + loadMs);
            main.post(() -> {
                if (!isCurrent(token) || state != State.PREPARING) return;
                long remainingSettle = Math.max(0L, settleReadyAt - SystemClock.elapsedRealtime());
                if (loadMs > 1000L) {
                    remainingSettle = Math.max(remainingSettle, service.prepareShanVoiceCapture());
                }
                main.postDelayed(() -> {
                    if (!isCurrent(token) || state != State.PREPARING) return;
                    bells.start(() -> {
                        if (!isCurrent(token) || state != State.PREPARING) return;
                        startRecording(token, threads, sessionStart, loadMs);
                    });
                }, remainingSettle);
            });
        } catch (MyanmarOfflineRuntime.ModelException e) {
            long loadMs = SystemClock.elapsedRealtime() - loadStart;
            main.post(() -> {
                synchronized (stateLock) {
                    if (!isCurrent(token)) return;
                    state = State.IDLE;
                }
                service.announceMyanmarOfflineStatus("Model error [" + e.code + "]: " + e.getMessage());
                service.saveMyanmarOfflineSummary(makeSummary(loadMs, 0L, 0, 0.0, 0, 0L,
                        SystemClock.elapsedRealtime() - sessionStart, e.returnCode, e.code + ": " + e.getMessage()));
            });
        }
    }

    private void startRecording(int token, int threads, long sessionStart, long loadMs) {
        if (!isCurrent(token) || state != State.PREPARING) return;
        if (!service.canUseMyanmarOfflineVoice()) {
            cancel("Canceled / Input lost");
            return;
        }
        synchronized (stateLock) {
            if (!isCurrent(token) || state != State.PREPARING) return;
            recording = true;
            openingMicrophone = true;
            state = State.RECORDING;
        }
        audioWorker.execute(() -> capture(token, threads, sessionStart, loadMs));
    }

    private void capture(int token, int threads, long sessionStart, long loadMs) {
        ShanMicrophone mic = null;
        ByteArrayOutputStream pcm = new ByteArrayOutputStream(RATE * BYTES_PER_SAMPLE * 5);
        byte[][] preRoll = new byte[PRE_ROLL_FRAMES][FRAME_BYTES];
        int[] preRollLengths = new int[PRE_ROLL_FRAMES];
        int preRollNext = 0;
        int preRollCount = 0;
        long recordStart = SystemClock.elapsedRealtime();
        long lastVoice = recordStart;
        boolean speechDetected = false;
        int calibrationCount = 0;
        double[] calibrationRms = new double[CALIBRATION_FRAMES];
        int candidateFrames = 0;
        double noiseFloor = 0.0;
        double sumSquares = 0.0;
        long sampleCountTotal = 0L;
        int peak = 0;
        float previousInput = 0.0f;
        float previousOutput = 0.0f;
        float bandHpPrevIn = 0.0f;
        float bandHpPrevOut = 0.0f;
        float bandLpPrevOut = 0.0f;
        double peakRms = 0.0;
        String readError = null;
        int audioSource = -1;
        String nsState = "unavailable";
        String aecState = "unavailable";
        String agcState = "unavailable";

        Log.i(TAG, "stage=audio_open_start token=" + token + " rate=" + RATE);
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            if (isCurrent(token) && recording) {
                try {
                    mic = ShanMicrophone.open(RATE, MYANMAR_SOURCES, FRAME_BYTES * 4, false);
                    recorder = mic;
                    if (isCurrent(token) && recording) {
                        mic.start();
                        audioSource = mic.getAudioSource();
                        nsState = mic.getNoiseSuppressorState();
                        aecState = mic.getEchoCancelerState();
                        agcState = mic.getAutomaticGainControlState();
                    }
                } catch (IllegalStateException initFailed) {
                    readError = "AUDIO_INIT_FAILED";
                }

                if (readError == null && mic != null && isCurrent(token) && recording) {
                    recordStart = SystemClock.elapsedRealtime();
                    lastVoice = recordStart;
                    Log.i(TAG, "stage=audio_recording token=" + token);
                    byte[] frame = new byte[FRAME_BYTES];
                    while (isCurrent(token) && recording) {
                        long now = SystemClock.elapsedRealtime();
                        if (now - recordStart >= MAX_DURATION_MS) break;
                        int read = mic.read(frame, 0, frame.length);
                        if (read <= 0) {
                            if (isCurrent(token) && recording) readError = "AUDIO_READ_" + read;
                            break;
                        }
                        int usable = read - (read % BYTES_PER_SAMPLE);
                        if (usable == 0) continue;

                        double frameSquares = 0.0;
                        double bandSquares = 0.0;
                        int frameSamples = usable / BYTES_PER_SAMPLE;
                        for (int i = 0; i < usable; i += BYTES_PER_SAMPLE) {
                            int raw = (short) ((frame[i] & 0xff) | (frame[i + 1] << 8));
                            float filtered = HIGH_PASS_ALPHA * (previousOutput + raw - previousInput);
                            previousInput = raw;
                            previousOutput = filtered;
                            int clean = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(filtered)));
                            frame[i] = (byte) (clean & 0xff);
                            frame[i + 1] = (byte) ((clean >> 8) & 0xff);

                            float hp = BAND_HP_ALPHA * (bandHpPrevOut + clean - bandHpPrevIn);
                            bandHpPrevIn = clean;
                            bandHpPrevOut = hp;
                            float bp = bandLpPrevOut + BAND_LP_ALPHA * (hp - bandLpPrevOut);
                            bandLpPrevOut = bp;

                            bandSquares += (double) bp * bp;
                            frameSquares += (double) clean * clean;
                            sumSquares += (double) clean * clean;
                            sampleCountTotal++;
                            peak = Math.max(peak, Math.abs(clean));
                        }

                        double frameRms = Math.sqrt(frameSquares / frameSamples);
                        double speechBandRatio = frameSquares <= 0.0 ? 0.0 : bandSquares / frameSquares;
                        peakRms = Math.max(peakRms, frameRms);
                        long frameEndMs = SystemClock.elapsedRealtime();

                        if (!speechDetected) {
                            System.arraycopy(frame, 0, preRoll[preRollNext], 0, usable);
                            preRollLengths[preRollNext] = usable;
                            preRollNext = (preRollNext + 1) % PRE_ROLL_FRAMES;
                            if (preRollCount < PRE_ROLL_FRAMES) preRollCount++;

                            if (calibrationCount < CALIBRATION_FRAMES) {
                                calibrationRms[calibrationCount++] = frameRms;
                                if (calibrationCount == CALIBRATION_FRAMES) {
                                    noiseFloor = calibrateNoiseFloor(calibrationRms);
                                    Log.i(TAG, "stage=noise_calibrated noiseFloor=" + noiseFloor
                                            + " startThreshold=" + startThreshold(noiseFloor)
                                            + " holdThreshold=" + holdThreshold(noiseFloor));
                                }
                            } else {
                                double onsetThreshold = startThreshold(noiseFloor);
                                if (frameRms >= onsetThreshold && speechBandRatio >= MIN_SPEECH_BAND_RATIO) {
                                    candidateFrames++;
                                    if (candidateFrames >= START_CONFIRMATION_FRAMES) {
                                        speechDetected = true;
                                        lastVoice = frameEndMs;
                                        int oldest = (preRollNext - preRollCount + PRE_ROLL_FRAMES) % PRE_ROLL_FRAMES;
                                        for (int i = 0; i < preRollCount; i++) {
                                            int index = (oldest + i) % PRE_ROLL_FRAMES;
                                            pcm.write(preRoll[index], 0, preRollLengths[index]);
                                        }
                                    }
                                } else {
                                    candidateFrames = 0;
                                    if (frameRms < onsetThreshold) noiseFloor = adaptNoiseFloor(noiseFloor, frameRms);
                                }
                            }
                            if (!speechDetected && frameEndMs - recordStart >= INITIAL_SILENCE_MS) break;
                        } else {
                            pcm.write(frame, 0, usable);
                            if (frameRms >= holdThreshold(noiseFloor)) {
                                lastVoice = frameEndMs;
                            } else if (frameEndMs - lastVoice >= TRAILING_SILENCE_MS) {
                                break;
                            }
                        }
                    }
                }
            }
        } catch (SecurityException e) {
            readError = "AUDIO_PERMISSION_REVOKED";
        } catch (RuntimeException e) {
            readError = "AUDIO_CAPTURE_" + e.getClass().getSimpleName() + ": " + KeyboardUtils.safeMessage(e);
        } finally {
            recording = false;
            if (mic != null) mic.release();
            if (recorder == mic) recorder = null;
            openingMicrophone = false;
            Log.i(TAG, "stage=audio_closed token=" + token);
        }

        if (!isCurrent(token)) return;
        if (readError != null) {
            final String error = readError;
            String summary = makeSummary(loadMs, sampleCountTotal, 0, sumSquares,
                    peak, 0L, SystemClock.elapsedRealtime() - sessionStart, -60, error);
            main.post(() -> fail(token, "AUDIO_CAPTURE", -60, error, summary));
            return;
        }

        byte[] raw = pcm.toByteArray();
        double rawSeconds = sampleCountTotal / (double) RATE;
        double finalStartThreshold = startThreshold(noiseFloor);
        double finalHoldThreshold = holdThreshold(noiseFloor);
        double trimThreshold = Math.max(160.0, finalHoldThreshold * 0.65);
        AudioCapture trimmed = trimAudio(raw, finalHoldThreshold, trimThreshold, peakRms);
        String sourceName = audioSource == MediaRecorder.AudioSource.VOICE_RECOGNITION
                ? "VOICE_RECOGNITION" : audioSource == MediaRecorder.AudioSource.MIC ? "MIC" : "unavailable";

        Log.i(TAG, "stage=audio_diagnostics audioSource=" + sourceName
                + " nsState=" + nsState + " aecState=" + aecState
                + " agcState=" + agcState + " noiseFloor=" + noiseFloor
                + " startThreshold=" + finalStartThreshold + " holdThreshold=" + finalHoldThreshold
                + " trimThreshold=" + trimThreshold
                + " peakRms=" + trimmed.peakRms + " voicedMs=" + trimmed.voicedMs
                + " averageVoicedRms=" + trimmed.averageVoicedRms
                + " rawSec=" + rawSeconds + " trimmedSec=" + trimmed.trimmedSeconds
                + " droppedTooQuiet=" + trimmed.droppedTooQuiet
                + " rawLen=" + raw.length + "->cleanedLen=" + trimmed.samples.length);

        if (trimmed.droppedTooQuiet || trimmed.samples.length == 0) {
            String summary = makeSummary(loadMs, sampleCountTotal, trimmed.samples.length,
                    sumSquares, peak, 0L, SystemClock.elapsedRealtime() - sessionStart, -61, "NO_SPEECH");
            main.post(() -> {
                synchronized (stateLock) {
                    if (!isCurrent(token)) return;
                    state = State.IDLE;
                }
                service.saveMyanmarOfflineSummary(summary);
                service.announceMyanmarOfflineStatus("No speech detected");
                bells.error();
            });
            return;
        }

        synchronized (stateLock) {
            if (!isCurrent(token) || state != State.RECORDING) return;
            state = State.PROCESSING;
        }
        main.post(() -> {
            if (isCurrent(token)) service.announceMyanmarOfflineStatus("Processing...");
        });

        final long capturedSamples = sampleCountTotal;
        final double capturedSquares = sumSquares;
        final int capturedPeak = peak;
        final AudioCapture finalCapture = trimmed;
        inferenceWorker.execute(() -> transcribe(token, threads, sessionStart, loadMs,
                capturedSamples, capturedSquares, capturedPeak, finalCapture));
    }

    private static double calibrateNoiseFloor(double[] rmsValues) {
        double[] sorted = rmsValues.clone();
        Arrays.sort(sorted);
        return clampNoiseFloor(sorted[Math.max(0, sorted.length / 4)]);
    }

    private static double adaptNoiseFloor(double noiseFloor, double frameRms) {
        return clampNoiseFloor(noiseFloor * 0.98 + frameRms * 0.02);
    }

    private static double clampNoiseFloor(double value) {
        return Math.max(0.0, Math.min(MAX_NOISE_FLOOR, value));
    }

    private static double startThreshold(double noiseFloor) {
        return Math.max(450.0, Math.min(1800.0, noiseFloor * 3.0));
    }

    private static double holdThreshold(double noiseFloor) {
        return Math.max(240.0, Math.min(1150.0, noiseFloor * 2.0));
    }

    private static AudioCapture trimAudio(byte[] raw, double voicedThreshold, double trimThreshold, double peakRms) {
        int totalSamples = raw.length / BYTES_PER_SAMPLE;
        int frameCount = (totalSamples + FRAME_SAMPLES - 1) / FRAME_SAMPLES;
        int firstActiveFrame = -1;
        int lastActiveFrame = -1;
        long voicedMs = 0L;
        long voicedSampleCount = 0L;
        double voicedSquares = 0.0;

        for (int frameIndex = 0; frameIndex < frameCount; frameIndex++) {
            int start = frameIndex * FRAME_SAMPLES;
            int end = Math.min(totalSamples, start + FRAME_SAMPLES);
            double squares = 0.0;
            for (int sampleIndex = start; sampleIndex < end; sampleIndex++) {
                int offset = sampleIndex * BYTES_PER_SAMPLE;
                int value = (short) ((raw[offset] & 0xff) | (raw[offset + 1] << 8));
                squares += (double) value * value;
            }
            int count = end - start;
            double frameRms = count == 0 ? 0.0 : Math.sqrt(squares / count);
            if (frameRms >= trimThreshold) {
                if (firstActiveFrame < 0) firstActiveFrame = frameIndex;
                lastActiveFrame = frameIndex;
            }
            if (frameRms >= voicedThreshold) {
                voicedMs += FRAME_DURATION_MS;
                voicedSquares += squares;
                voicedSampleCount += count;
            }
        }

        double averageVoicedRms = voicedSampleCount == 0L ? 0.0 : Math.sqrt(voicedSquares / voicedSampleCount);
        if (firstActiveFrame < 0 || lastActiveFrame < 0) {
            return new AudioCapture(new float[0], 0.0, voicedMs, averageVoicedRms, peakRms, true);
        }

        int firstSample = Math.max(0, firstActiveFrame * FRAME_SAMPLES - SILENCE_PAD_SAMPLES);
        int afterLastSample = Math.min(totalSamples, (lastActiveFrame + 1) * FRAME_SAMPLES + SILENCE_PAD_SAMPLES);
        int count = Math.max(0, afterLastSample - firstSample);
        double trimmedSeconds = count / (double) RATE;
        boolean droppedTooQuiet = voicedMs < MIN_VOICED_MS
                || averageVoicedRms < NEAR_FIELD_RMS_FLOOR
                || peakRms < MIN_PEAK_RMS;
        if (droppedTooQuiet || count == 0) {
            return new AudioCapture(new float[0], trimmedSeconds, voicedMs, averageVoicedRms, peakRms, true);
        }

        float[] samples = new float[count];
        for (int i = 0; i < count; i++) {
            int offset = (firstSample + i) * BYTES_PER_SAMPLE;
            short value = (short) ((raw[offset] & 0xff) | (raw[offset + 1] << 8));
            samples[i] = value / 32768.0f;
        }
        return new AudioCapture(samples, trimmedSeconds, voicedMs, averageVoicedRms, peakRms, false);
    }

    private void transcribe(int token, int threads, long sessionStart, long preparedLoadMs,
                            long rawSamples, double rawSquares, int peak, AudioCapture audio) {
        MyanmarOfflineRuntime.InferenceResult result;
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE);
            Log.i(TAG, "stage=inference_start token=" + token + " samples=" + audio.samples.length
                    + " threads=" + threads);
            result = runtime.transcribe(audio.samples, threads);
        } catch (MyanmarOfflineRuntime.ModelException e) {
            String summary = makeSummary(preparedLoadMs, rawSamples, audio.samples.length,
                    rawSquares, peak, 0L, SystemClock.elapsedRealtime() - sessionStart,
                    e.returnCode, e.code + ": " + e.getMessage());
            main.post(() -> fail(token, e.code, e.returnCode, e.getMessage(), summary));
            return;
        }

        long totalMs = SystemClock.elapsedRealtime() - sessionStart;
        String summary = makeSummary(Math.max(preparedLoadMs, result.loadMs), rawSamples, audio.samples.length,
                rawSquares, peak, result.decodeMs, totalMs, result.returnCode, "");
        if (!isCurrent(token)) {
            Log.i(TAG, "stage=inference_discarded reason=input_lost token=" + token);
            return;
        }
        if (result.text == null || result.text.trim().isEmpty()) {
            main.post(() -> {
                synchronized (stateLock) {
                    if (!isCurrent(token)) return;
                    state = State.IDLE;
                }
                service.saveMyanmarOfflineSummary(summary);
                service.announceMyanmarOfflineStatus("No speech detected");
                bells.error();
            });
            return;
        }
        service.commitMyanmarOfflineTranscript(result.text, (inserted, charCount) -> {
            synchronized (stateLock) {
                if (isCurrent(token)) state = State.IDLE;
            }
            if (inserted) {
                service.saveMyanmarOfflineSummary(summary + "\ncommit=1\nchars=" + charCount);
                bells.success();
            } else {
                service.saveMyanmarOfflineSummary(summary + "\ncommit=0\nerror=INPUT_LOST");
            }
        });
    }

    private String makeSummary(long loadMs, long rawSamples, int trimmedSamples,
                               double rawSumSquares, int peak, long decodeMs, long totalMs,
                               int returnCode, String error) {
        double rawSec = rawSamples / (double) RATE;
        double trimmedSec = trimmedSamples / (double) RATE;
        double rms = rawSamples == 0 ? 0.0 : Math.sqrt(rawSumSquares / rawSamples);
        return String.format(Locale.US,
                "load_ms=%d\nraw_sec=%.2f\ntrimmed_sec=%.2f\nrms=%.1f\npeak=%d\ndecode_ms=%d\ntotal_ms=%d\nreturn_code=%d\nerror=%s\nthreads_ms=%s",
                loadMs, rawSec, trimmedSec, rms, peak, decodeMs, totalMs, returnCode,
                error == null || error.isEmpty() ? "none" : error.replace('\n', ' '),
                service.getMyanmarOfflineThreadTimings());
    }

    private void fail(int token, String code, int returnCode, String message, String summary) {
        synchronized (stateLock) {
            if (!isCurrent(token)) return;
            state = State.IDLE;
        }
        service.saveMyanmarOfflineSummary(summary);
        service.announceMyanmarOfflineStatus("Error [" + code + ", " + returnCode + "]: " + message);
        Log.e(TAG, "stage=voice_error code=" + code + " return_code=" + returnCode + " message=" + message);
        bells.error();
    }

    private void stopRecording() {
        recording = false;
        Log.i(TAG, "stage=audio_stop_requested");
    }

    void cancelForInputLoss() {
        if (!isActive()) return;
        cancel("Canceled / Input lost");
    }

    private void cancel(String message) {
        final int token;
        synchronized (stateLock) {
            token = generation;
            generation++;
            recording = false;
            state = destroyed ? State.DESTROYED : State.IDLE;
        }
        bells.cancelPending();
        service.announceMyanmarOfflineStatus(message);
        Log.i(TAG, "stage=voice_cancel token=" + token + " reason=" + message);
    }

    void destroy() {
        boolean shouldCancel;
        synchronized (stateLock) {
            if (destroyed) return;
            shouldCancel = isActive();
            if (shouldCancel) {
                generation++;
                recording = false;
            }
            destroyed = true;
            state = State.DESTROYED;
        }
        if (shouldCancel) {
            bells.cancelPending();
            service.announceMyanmarOfflineStatus("Canceled / Input lost");
        }
        audioWorker.shutdownNow();
        inferenceWorker.shutdown();
        runtime.requestRelease();
    }

    private boolean isCurrent(int token) {
        return !destroyed && generation == token;
    }
}

