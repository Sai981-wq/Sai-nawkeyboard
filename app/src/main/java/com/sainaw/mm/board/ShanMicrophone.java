package com.sainaw.mm.board;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;

final class ShanMicrophone {
    private static final class EffectSetup {
        final AudioEffect effect;
        final String state;

        EffectSetup(AudioEffect effect, String state) {
            this.effect = effect;
            this.state = state;
        }
    }

    private final int rate;
    private final int bufferBytes;
    private final int[] sources;
    private final boolean enableAgc;

    private int sourceIndex;
    private volatile AudioRecord activeRecorder;
    private AudioRecord recorder;
    private NoiseSuppressor noiseSuppressor;
    private AcousticEchoCanceler echoCanceler;
    private AutomaticGainControl automaticGainControl;

    private int audioSource = -1;
    private String noiseSuppressorState = "unavailable";
    private String echoCancelerState = "unavailable";
    private String automaticGainControlState = "unavailable";
    private boolean started;
    private boolean released;

    private ShanMicrophone(int rate, int bufferBytes, int[] sources, int sourceIndex,
                           boolean enableAgc, AudioRecord recorder) {
        this.rate = rate;
        this.bufferBytes = bufferBytes;
        this.sources = sources;
        this.sourceIndex = sourceIndex;
        this.enableAgc = enableAgc;
        this.recorder = recorder;
        this.activeRecorder = recorder;
        this.audioSource = sources[sourceIndex];
        attachEffects(recorder.getAudioSessionId());
    }

    @SuppressLint("MissingPermission")
    static ShanMicrophone open(int rate, int[] sources, int minBufferFloorBytes, boolean enableAgc) {
        if (rate <= 0) throw new IllegalArgumentException("rate must be positive");
        if (sources == null || sources.length == 0) {
            throw new IllegalArgumentException("sources must not be empty");
        }
        int minBuffer = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufferBytes = Math.max(minBufferFloorBytes, minBuffer > 0 ? minBuffer * 2 : minBufferFloorBytes);

        RuntimeException lastFailure = null;
        for (int i = 0; i < sources.length; i++) {
            AudioRecord candidate = null;
            try {
                candidate = createInitializedRecord(sources[i], rate, bufferBytes);
                return new ShanMicrophone(rate, bufferBytes, sources, i, enableAgc, candidate);
            } catch (RuntimeException failure) {
                lastFailure = failure;
                releaseRecordQuietly(candidate);
            }
        }
        throw lastFailure != null ? lastFailure : new IllegalStateException("Unable to create AudioRecord");
    }

    @SuppressLint("MissingPermission")
    private static AudioRecord createInitializedRecord(int source, int rate, int bufferBytes) {
        AudioRecord record = new AudioRecord(
                source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes);
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            releaseRecordQuietly(record);
            throw new IllegalStateException("AudioRecord not initialized");
        }
        return record;
    }

    private void attachEffects(int sessionId) {
        EffectSetup ns = setupEffect(
                () -> NoiseSuppressor.isAvailable() ? NoiseSuppressor.create(sessionId) : null,
                NoiseSuppressor.isAvailable(), true);
        noiseSuppressor = (NoiseSuppressor) ns.effect;
        noiseSuppressorState = ns.state;

        EffectSetup aec = setupEffect(
                () -> AcousticEchoCanceler.isAvailable() ? AcousticEchoCanceler.create(sessionId) : null,
                AcousticEchoCanceler.isAvailable(), true);
        echoCanceler = (AcousticEchoCanceler) aec.effect;
        echoCancelerState = aec.state;

        EffectSetup agc = setupEffect(
                () -> AutomaticGainControl.isAvailable() ? AutomaticGainControl.create(sessionId) : null,
                AutomaticGainControl.isAvailable(), enableAgc);
        automaticGainControl = (AutomaticGainControl) agc.effect;
        automaticGainControlState = agc.state;
    }

    private interface EffectCreator {
        AudioEffect create();
    }

    private static EffectSetup setupEffect(EffectCreator creator, boolean available, boolean enable) {
        if (!available) return new EffectSetup(null, "unavailable");
        AudioEffect effect = null;
        try {
            effect = creator.create();
            if (effect == null) return new EffectSetup(null, "create_failed");
            int res = effect.setEnabled(enable);
            boolean ok = res == AudioEffect.SUCCESS && effect.getEnabled() == enable;
            if (!ok) {
                releaseEffectQuietly(effect);
                return new EffectSetup(null, enable ? "enable_failed" : "disable_failed");
            }
            return new EffectSetup(effect, enable ? "enabled" : "disabled");
        } catch (RuntimeException | LinkageError ignored) {
            releaseEffectQuietly(effect);
            return new EffectSetup(null, "error");
        }
    }

    synchronized void start() {
        if (released) throw new IllegalStateException("Capture device released");
        RuntimeException lastFailure = null;
        while (sourceIndex < sources.length) {
            try {
                if (recorder == null) {
                    recorder = createInitializedRecord(sources[sourceIndex], rate, bufferBytes);
                    activeRecorder = recorder;
                    audioSource = sources[sourceIndex];
                    attachEffects(recorder.getAudioSessionId());
                }
                recorder.startRecording();
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("AudioRecord failed to start");
                }
                started = true;
                return;
            } catch (RuntimeException failure) {
                lastFailure = failure;
                releaseCurrent();
                sourceIndex++;
            }
        }
        released = true;
        throw lastFailure != null ? lastFailure : new IllegalStateException("Unable to start AudioRecord");
    }

    int read(byte[] data, int offset, int count) {
        AudioRecord record = activeRecorder;
        return record != null ? record.read(data, offset, count) : AudioRecord.ERROR_INVALID_OPERATION;
    }

    synchronized void stop() {
        if (!started || released || recorder == null) return;
        try {
            if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop();
            }
        } catch (RuntimeException ignored) { }
        started = false;
    }

    synchronized void release() {
        if (released) return;
        releaseCurrent();
        released = true;
    }

    private void releaseCurrent() {
        activeRecorder = null;
        releaseEffectQuietly(noiseSuppressor);
        releaseEffectQuietly(echoCanceler);
        releaseEffectQuietly(automaticGainControl);
        noiseSuppressor = null;
        echoCanceler = null;
        automaticGainControl = null;
        releaseRecordQuietly(recorder);
        recorder = null;
        started = false;
    }

    private static void releaseEffectQuietly(AudioEffect effect) {
        if (effect == null) return;
        try { effect.release(); } catch (RuntimeException | LinkageError ignored) { }
    }

    private static void releaseRecordQuietly(AudioRecord record) {
        if (record == null) return;
        try {
            if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop();
            }
        } catch (RuntimeException ignored) { }
        try { record.release(); } catch (RuntimeException ignored) { }
    }

    int getAudioSource() { return audioSource; }
    String getNoiseSuppressorState() { return noiseSuppressorState; }
    String getEchoCancelerState() { return echoCancelerState; }
    String getAutomaticGainControlState() { return automaticGainControlState; }
}

