package com.sainaw.mm.board;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Handler;
import android.speech.RecognitionListener;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

final class SystemVoiceInput {
    private static final int ERROR_SERVER_DISCONNECTED_COMPAT = 11;
    private static final long VOICE_READY_TIMEOUT_MS = 6_500L;
    private static final long VOICE_RESULT_TIMEOUT_MS = 8_000L;
    private static final long VOICE_RETRY_DELAY_MS = 450L;
    private static final long VOICE_COMPLETE_SILENCE_MS = 1_800L;
    private static final long VOICE_POSSIBLY_COMPLETE_SILENCE_MS = 1_500L;

    private final SaiNawKeyboardService service;
    private final Handler handler;

    private SpeechRecognizer speechRecognizer;
    private boolean isListening = false;
    private boolean isSpeechReady = false;
    private boolean hasRetriedWakeUp = false;
    private boolean destroyed = false;
    private int activeRecognizerId = 0;
    private int voiceSessionToken = 0;
    private String activeVoiceLanguageTag = "my-MM";
    private Runnable pendingVoiceStartTask;
    private Runnable voiceReadyWatchdog;
    private Runnable voiceResultWatchdog;

    SystemVoiceInput(SaiNawKeyboardService service, Handler handler) {
        this.service = service;
        this.handler = handler;
    }

    boolean isPending() {
        return !destroyed && (pendingVoiceStartTask != null || isListening || isSpeechReady);
    }

    void toggle() {
        if (destroyed || !KeyboardUtils.ensureRecordAudioPermission(service)) return;

        if (isListening) {
            if (speechRecognizer != null && isSpeechReady) {
                try {
                    speechRecognizer.stopListening();
                } catch (Exception ignored) {
                    destroySpeechRecognizer(true);
                }
                isListening = false;
            } else {
                stopIfActive();
            }
            return;
        }
        hasRetriedWakeUp = false;
        launchVoiceSession(false);
    }

    void stopIfActive() {
        voiceSessionToken++;
        cancelVoiceTimers();
        if (speechRecognizer != null && isListening) {
            try { speechRecognizer.cancel(); } catch (Exception ignored) { }
        }
        isListening = false;
        isSpeechReady = false;
    }

    void destroy() {
        destroyed = true;
        destroySpeechRecognizer(false);
    }

    private void cancelVoiceTimers() {
        if (pendingVoiceStartTask != null) {
            handler.removeCallbacks(pendingVoiceStartTask);
            pendingVoiceStartTask = null;
        }
        if (voiceReadyWatchdog != null) {
            handler.removeCallbacks(voiceReadyWatchdog);
            voiceReadyWatchdog = null;
        }
        if (voiceResultWatchdog != null) {
            handler.removeCallbacks(voiceResultWatchdog);
            voiceResultWatchdog = null;
        }
    }

    private static void safeDestroySpeechRecognizer(SpeechRecognizer old) {
        if (old == null) return;
        try { old.cancel(); } catch (Exception ignored) { }
        try { old.destroy(); } catch (Exception ignored) { }
    }

    private void destroySpeechRecognizer(boolean asyncCleanup) {
        activeRecognizerId++;
        voiceSessionToken++;
        cancelVoiceTimers();
        isListening = false;
        isSpeechReady = false;

        final SpeechRecognizer old = speechRecognizer;
        speechRecognizer = null;
        if (old != null) {
            if (asyncCleanup) handler.post(() -> safeDestroySpeechRecognizer(old));
            else safeDestroySpeechRecognizer(old);
        }
    }

    private ComponentName resolvePreferredSpeechService() {
        try {
            PackageManager pm = service.getPackageManager();
            List<ResolveInfo> services = pm.queryIntentServices(
                    new Intent(RecognitionService.SERVICE_INTERFACE), 0);
            if (services == null || services.isEmpty()) return null;

            ComponentName googleAppFallback = null;
            for (ResolveInfo info : services) {
                if (info == null || info.serviceInfo == null) continue;
                String pkg = info.serviceInfo.packageName;
                String cls = info.serviceInfo.name;
                if (pkg == null || cls == null) continue;
                if ("com.google.android.tts".equals(pkg)) return new ComponentName(pkg, cls);
                if (googleAppFallback == null && "com.google.android.googlequicksearchbox".equals(pkg)) {
                    googleAppFallback = new ComponentName(pkg, cls);
                }
            }
            return googleAppFallback;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String selectBestVoiceResult(ArrayList<String> results, float[] scores, String languageTag) {
        if (results == null || results.isEmpty()) return "";
        boolean expectMyanmar = "my-MM".equalsIgnoreCase(languageTag);
        String best = null;
        float bestScore = -1.0f;

        for (int i = 0; i < results.size(); i++) {
            String candidate = results.get(i);
            if (candidate == null) continue;
            String trimmed = candidate.trim();
            if (trimmed.isEmpty()) continue;

            boolean hasMyanmar = KeyboardUtils.containsMyanmarOrShanScript(trimmed);
            if (expectMyanmar != hasMyanmar) continue;

            float score = (scores != null && i < scores.length) ? scores[i] : 0.0f;
            if (best == null || score > bestScore) {
                best = trimmed;
                bestScore = score;
            }
        }

        if (best == null) {
            for (String candidate : results) {
                if (candidate != null && !candidate.trim().isEmpty()) {
                    best = candidate.trim();
                    break;
                }
            }
        }
        if (best == null) return "";
        return expectMyanmar ? Normalizer.normalize(best, Normalizer.Form.NFC) : best;
    }

    private Intent createSpeechIntent() {
        String voiceLang = (service.getCurrentLanguageId() == 1) ? "my-MM" : "en-US";
        activeVoiceLanguageTag = voiceLang;
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, voiceLang);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, voiceLang);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, VOICE_COMPLETE_SILENCE_MS);
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, VOICE_POSSIBLY_COMPLETE_SILENCE_MS);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, service.getPackageName());
        return intent;
    }

    private SpeechRecognizer getOrCreateSpeechRecognizer() {
        if (speechRecognizer != null) return speechRecognizer;

        ComponentName preferredService = resolvePreferredSpeechService();
        if (preferredService == null && !SpeechRecognizer.isRecognitionAvailable(service)) return null;

        final int myRecognizerId = ++activeRecognizerId;
        SpeechRecognizer recognizer = null;
        if (preferredService != null) {
            try { recognizer = SpeechRecognizer.createSpeechRecognizer(service, preferredService); }
            catch (Exception ignored) { }
        }
        if (recognizer == null) recognizer = SpeechRecognizer.createSpeechRecognizer(service);

        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle p) {
                if (destroyed || myRecognizerId != activeRecognizerId) return;
                if (voiceReadyWatchdog != null) {
                    handler.removeCallbacks(voiceReadyWatchdog);
                    voiceReadyWatchdog = null;
                }
                isSpeechReady = true;
                hasRetriedWakeUp = false;
                service.silenceTalkBack();
                service.playVoiceHaptic();
            }

            @Override public void onBeginningOfSpeech() { }
            @Override public void onRmsChanged(float r) { }
            @Override public void onBufferReceived(byte[] b) { }

            @Override
            public void onEndOfSpeech() {
                if (destroyed || myRecognizerId != activeRecognizerId) return;
                isListening = false;
                final int token = voiceSessionToken;
                if (voiceResultWatchdog != null) handler.removeCallbacks(voiceResultWatchdog);
                voiceResultWatchdog = () -> {
                    if (!destroyed && token == voiceSessionToken && myRecognizerId == activeRecognizerId) {
                        destroySpeechRecognizer(true);
                        service.playVoiceHaptic();
                    }
                };
                handler.postDelayed(voiceResultWatchdog, VOICE_RESULT_TIMEOUT_MS);
            }

            @Override
            public void onError(int error) {
                if (destroyed || myRecognizerId != activeRecognizerId) return;
                boolean wasReady = isSpeechReady;
                cancelVoiceTimers();
                isListening = false;
                isSpeechReady = false;

                boolean needsRebuild = error == ERROR_SERVER_DISCONNECTED_COMPAT
                        || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                        || error == SpeechRecognizer.ERROR_CLIENT
                        || error == SpeechRecognizer.ERROR_AUDIO
                        || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS;
                if (needsRebuild) destroySpeechRecognizer(true);

                boolean isWakeUpFailure = !wasReady && (
                        error == SpeechRecognizer.ERROR_NETWORK
                        || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                        || error == SpeechRecognizer.ERROR_SERVER
                        || error == SpeechRecognizer.ERROR_CLIENT
                        || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                        || error == SpeechRecognizer.ERROR_AUDIO
                        || error == ERROR_SERVER_DISCONNECTED_COMPAT);

                if (isWakeUpFailure && !hasRetriedWakeUp) {
                    hasRetriedWakeUp = true;
                    launchVoiceSession(true);
                    return;
                }
                service.playVoiceHaptic();
            }

            @Override
            public void onResults(Bundle r) {
                if (destroyed || myRecognizerId != activeRecognizerId) return;
                cancelVoiceTimers();
                isListening = false;
                isSpeechReady = false;
                hasRetriedWakeUp = false;

                ArrayList<String> matches = (r != null) ? r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                float[] scores = (r != null) ? r.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES) : null;
                String bestResult = selectBestVoiceResult(matches, scores, activeVoiceLanguageTag);
                if (!bestResult.isEmpty()) {
                    service.commitSystemVoiceTranscript(bestResult + " ");
                }
            }

            @Override public void onPartialResults(Bundle p) { }
            @Override public void onEvent(int t, Bundle p) { }
        });

        speechRecognizer = recognizer;
        return recognizer;
    }

    private void launchVoiceSession(final boolean isRetry) {
        if (destroyed) return;
        cancelVoiceTimers();
        final int sessionToken = ++voiceSessionToken;

        long delayMs = isRetry ? VOICE_RETRY_DELAY_MS : service.prepareShanVoiceCapture();

        Runnable startTask = () -> {
            pendingVoiceStartTask = null;
            if (destroyed || sessionToken != voiceSessionToken) return;

            SpeechRecognizer recognizer = getOrCreateSpeechRecognizer();
            if (recognizer == null) return;

            try {
                isListening = true;
                isSpeechReady = false;
                recognizer.startListening(createSpeechIntent());

                voiceReadyWatchdog = () -> {
                    if (!destroyed && sessionToken == voiceSessionToken && isListening && !isSpeechReady) {
                        destroySpeechRecognizer(true);
                        if (!hasRetriedWakeUp) {
                            hasRetriedWakeUp = true;
                            launchVoiceSession(true);
                        } else {
                            service.playVoiceHaptic();
                        }
                    }
                };
                handler.postDelayed(voiceReadyWatchdog, VOICE_READY_TIMEOUT_MS);
            } catch (Exception e) {
                destroySpeechRecognizer(true);
                if (!hasRetriedWakeUp) {
                    hasRetriedWakeUp = true;
                    launchVoiceSession(true);
                }
            }
        };

        if (delayMs <= 0L) startTask.run();
        else {
            pendingVoiceStartTask = startTask;
            handler.postDelayed(startTask, delayMs);
        }
    }
}
