package com.sainaw.mm.board;

import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.inputmethod.InputConnection;

final class SaiNawEchoController {
    private static final long SMART_ECHO_DELAY_MS = 65L;
    private static final int SHADOW_MAX_LEN = 128;

    private final SaiNawKeyboardService service;
    private final Handler handler;
    private final AccessibilityManager accessibilityManager;

    private final StringBuilder shadowLine = new StringBuilder(SHADOW_MAX_LEN);
    private final StringBuilder currentWord = new StringBuilder(64);
    private boolean shadowNeedsResync = true;

    private boolean useSmartEcho = false;
    private boolean useMmPhonetic = true;
    private boolean useShanPhonetic = true;

    private TextToSpeech shanTts;
    private volatile boolean isShanTtsSpeaking = false;
    private volatile boolean released = false;
    private String lastShanText = "";
    private long lastShanTime = 0;

    private Runnable pendingAnnouncementTask;
    private Runnable pendingSmartEchoTask;
    private final Runnable silenceTalkBackTask = this::silenceTalkBack;

    SaiNawEchoController(SaiNawKeyboardService service,
                         Handler handler,
                         AccessibilityManager accessibilityManager) {
        this.service = service;
        this.handler = handler;
        this.accessibilityManager = accessibilityManager;
        initTts();
    }

    private void initTts() {
        shanTts = new TextToSpeech(service, status -> {
            if (released || shanTts == null || status != TextToSpeech.SUCCESS) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                shanTts.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
            }
            shanTts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) { isShanTtsSpeaking = true; }
                @Override public void onDone(String utteranceId) { isShanTtsSpeaking = false; }
                @Override public void onError(String utteranceId) { isShanTtsSpeaking = false; }
                @Override public void onError(String utteranceId, int errorCode) { isShanTtsSpeaking = false; }
            });
        }, "com.shan.tts");
    }

    void loadSettings(SharedPreferences prefs) {
        if (prefs == null) return;
        useSmartEcho = prefs.getBoolean("smart_echo", false);
        useMmPhonetic = prefs.getBoolean("use_phonetic_sounds", true);
        useShanPhonetic = prefs.getBoolean("use_shan_phonetic_sounds", true);
    }

    boolean isSmartEchoEnabled() { return useSmartEcho; }
    boolean isMmPhoneticEnabled() { return useMmPhonetic; }
    boolean isShanPhoneticEnabled() { return useShanPhonetic; }
    boolean isShadowNeedsResync() { return shadowNeedsResync; }
    String getCurrentWord() { return currentWord.toString(); }
    int getCurrentWordLength() { return currentWord.length(); }
    String getCurrentWordOrNull() { return currentWord.length() > 0 ? currentWord.toString() : null; }

    boolean isAccessibilityEnabled() {
        return accessibilityManager != null && accessibilityManager.isEnabled();
    }

    boolean isTouchExplorationEnabled() {
        return accessibilityManager != null && accessibilityManager.isTouchExplorationEnabled();
    }

    void markShadowNeedsResync() {
        shadowNeedsResync = true;
    }

    void clearCurrentWord() {
        currentWord.setLength(0);
    }

    void resetShadow(boolean markResync) {
        shadowLine.setLength(0);
        currentWord.setLength(0);
        shadowNeedsResync = markResync;
    }

    void syncIfNeeded(InputConnection ic) {
        if (useSmartEcho || shadowNeedsResync) {
            syncShadowFromIc(ic);
        }
    }

    void syncShadowFromIc(InputConnection ic) {
        shadowLine.setLength(0);
        currentWord.setLength(0);
        if (ic == null) {
            shadowNeedsResync = false;
            return;
        }
        CharSequence before = ic.getTextBeforeCursor(SHADOW_MAX_LEN, 0);
        if (before != null && before.length() > 0) {
            String s = before.toString();
            int lastNewLine = s.lastIndexOf('\n');
            shadowLine.append(lastNewLine != -1 ? s.substring(lastNewLine + 1) : s);
            extractCurrentWordFromShadow();
        }
        shadowNeedsResync = false;
    }

    void appendIfSynced(CharSequence text) {
        if (!shadowNeedsResync && text != null) {
            appendToShadow(text);
        }
    }

    void appendToShadow(CharSequence text) {
        if (text == null || text.length() == 0) return;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                shadowLine.setLength(0);
                currentWord.setLength(0);
            } else {
                shadowLine.append(c);
                if (isWordBoundary(c)) currentWord.setLength(0);
                else currentWord.append(c);
            }
        }
        if (shadowLine.length() > SHADOW_MAX_LEN) {
            shadowLine.delete(0, shadowLine.length() - SHADOW_MAX_LEN);
        }
    }

    void deleteTrailingShadow(int count) {
        if (count > 0 && shadowLine.length() >= count) {
            shadowLine.delete(shadowLine.length() - count, shadowLine.length());
        }
    }

    boolean computeCapsFromShadow() {
        int len = shadowLine.length();
        if (len == 0) return true;
        int i = len - 1;
        boolean sawSpace = false;
        while (i >= 0 && shadowLine.charAt(i) == ' ') {
            sawSpace = true;
            i--;
        }
        if (i < 0) return true;
        char lastNonSpace = shadowLine.charAt(i);
        return sawSpace && (lastNonSpace == '.' || lastNonSpace == '!' || lastNonSpace == '?');
    }

    private void extractCurrentWordFromShadow() {
        currentWord.setLength(0);
        int len = shadowLine.length();
        int start = len;
        while (start > 0 && !isWordBoundary(shadowLine.charAt(start - 1))) start--;
        if (start < len) currentWord.append(shadowLine, start, len);
    }

    private static boolean isWordBoundary(char c) {
        return Character.isWhitespace(c) || c == '\u104A' || c == '\u104B';
    }

    private String formatEchoTextForChar(String raw) {
        String clean = KeyboardUtils.stripZwsp(raw);
        if (clean.isEmpty()) return "";
        if (" ".equals(clean)) return "Space";
        if ("\n".equals(clean)) return "New line";
        if ("\t".equals(clean)) return "Tab";
        SaiNawLabelManager labelManager = service.getLabelManager();
        int langId = service.getCurrentLanguageId();
        if (clean.length() == 1 && labelManager != null) {
            boolean checkPhonetic = (langId == 1 && useMmPhonetic)
                    || (langId == 2 && useShanPhonetic);
            if (checkPhonetic) {
                String phonetic = labelManager.getPronunciation(clean.charAt(0));
                if (phonetic != null && !phonetic.isEmpty()) return phonetic;
            }
        }
        return clean;
    }

    private static String extractDeletedDiff(CharSequence beforeCustom, CharSequence afterCustom) {
        String beforeStr = KeyboardUtils.stripZwsp(beforeCustom != null ? beforeCustom.toString() : "");
        if (beforeStr.isEmpty()) return "";
        String afterStr = KeyboardUtils.stripZwsp(afterCustom != null ? afterCustom.toString() : "");
        if (afterStr.isEmpty()) return beforeStr;

        for (int k = beforeStr.length() - 1; k >= 1; k--) {
            if (afterStr.endsWith(beforeStr.substring(0, k))) {
                return beforeStr.substring(k);
            }
        }
        return beforeStr.equals(afterStr) ? "" : beforeStr.substring(beforeStr.length() - 1);
    }

    void cancelPendingSpeechTasks() {
        if (pendingSmartEchoTask != null) {
            handler.removeCallbacks(pendingSmartEchoTask);
            pendingSmartEchoTask = null;
        }
        if (pendingAnnouncementTask != null) {
            handler.removeCallbacks(pendingAnnouncementTask);
            pendingAnnouncementTask = null;
        }
        handler.removeCallbacks(silenceTalkBackTask);
    }

    void silenceTalkBack() {
        if (isAccessibilityEnabled()) {
            accessibilityManager.interrupt();
        }
    }

    int prepareVoiceCapture() {
        cancelPendingSpeechTasks();
        stopSpeech();
        if (isAccessibilityEnabled()) {
            accessibilityManager.interrupt();
            return 225;
        }
        return 0;
    }

    void stopSpeech() {
        handler.removeCallbacks(silenceTalkBackTask);
        lastShanText = "";
        lastShanTime = 0;
        if (isShanTtsSpeaking && shanTts != null) {
            isShanTtsSpeaking = false;
            try { shanTts.stop(); } catch (Exception ignored) { }
        }
    }

    void echoDelayed(String text) {
        if (useSmartEcho) {
            announceTextDelayed(text, SMART_ECHO_DELAY_MS);
        }
    }

    void echoDeletedChar(String deletedStr) {
        if (!useSmartEcho) return;
        announceTextDelayed(deletedStr != null && !deletedStr.isEmpty()
                ? "Deleted " + formatEchoTextForChar(deletedStr)
                : "Delete", SMART_ECHO_DELAY_MS);
    }

    void echoCustomDeleted(CharSequence beforeCustom, CharSequence afterCustom) {
        if (!useSmartEcho) return;
        String customDeleted = extractDeletedDiff(beforeCustom, afterCustom);
        announceTextDelayed(!customDeleted.isEmpty()
                ? "Deleted " + formatEchoTextForChar(customDeleted)
                : "Deleted", SMART_ECHO_DELAY_MS);
    }

    void scheduleSmartEchoFromEditBox(final String fallbackText) {
        if (!useSmartEcho) return;
        cancelPendingSpeechTasks();
        pendingSmartEchoTask = () -> {
            pendingSmartEchoTask = null;
            if (released || !useSmartEcho) return;
            InputConnection curIc = service.getCurrentInputConnection();
            if (curIc == null) return;
            syncShadowFromIc(curIc);
            String word = KeyboardUtils.stripZwsp(currentWord.toString()).trim();
            if (!word.isEmpty()) {
                dispatchAnnouncement(word);
            } else if (fallbackText != null && !fallbackText.isEmpty()) {
                String cleanFallback = KeyboardUtils.stripZwsp(fallbackText);
                if (!cleanFallback.isEmpty()) {
                    CharSequence tail = curIc.getTextBeforeCursor(cleanFallback.length() + 4, 0);
                    String cleanTail = KeyboardUtils.stripZwsp(tail != null ? tail.toString() : "");
                    if (cleanTail.endsWith(cleanFallback)) {
                        dispatchAnnouncement(formatEchoTextForChar(cleanFallback));
                    }
                }
            }
        };
        handler.postDelayed(pendingSmartEchoTask, SMART_ECHO_DELAY_MS);
    }

    void announceText(String text) {
        announceTextDelayed(text, 0L);
    }

    private void announceTextDelayed(String text, long delayMs) {
        if (released || text == null || service.isVoicePathPending()) return;
        final String cleanText = KeyboardUtils.stripZwsp(text).trim();
        if (cleanText.isEmpty()) return;

        if (pendingAnnouncementTask != null) {
            handler.removeCallbacks(pendingAnnouncementTask);
            pendingAnnouncementTask = null;
        }
        if (delayMs <= 0L) {
            dispatchAnnouncement(cleanText);
        } else {
            pendingAnnouncementTask = () -> {
                pendingAnnouncementTask = null;
                if (!released) dispatchAnnouncement(cleanText);
            };
            handler.postDelayed(pendingAnnouncementTask, delayMs);
        }
    }

    private void dispatchAnnouncement(String text) {
        if (released || text == null || text.isEmpty() || service.isVoicePathPending()) return;

        if (service.getCurrentLanguageId() == 2 && useShanPhonetic
                && KeyboardUtils.containsMyanmarOrShanScript(text)) {
            long now = System.currentTimeMillis();
            if (text.equals(lastShanText) && (now - lastShanTime < 80)) return;
            if (shanTts != null) {
                Bundle params = new Bundle();
                params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_ACCESSIBILITY);
                if (shanTts.speak(text, TextToSpeech.QUEUE_FLUSH, params, "shan_tts_utterance") == TextToSpeech.SUCCESS) {
                    silenceTalkBack();
                    handler.removeCallbacks(silenceTalkBackTask);
                    handler.postDelayed(silenceTalkBackTask, 15);
                    handler.postDelayed(silenceTalkBackTask, 40);
                    isShanTtsSpeaking = true;
                    lastShanText = text;
                    lastShanTime = now;
                    return;
                }
                isShanTtsSpeaking = false;
            }
        }

        handler.removeCallbacks(silenceTalkBackTask);
        if (isAccessibilityEnabled()) {
            View kv = service.getKeyboardView();
            if (kv != null && kv.getParent() != null) {
                kv.announceForAccessibility(text);
            } else {
                AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_ANNOUNCEMENT);
                event.setPackageName(service.getPackageName());
                event.setClassName(SaiNawKeyboardService.class.getName());
                event.getText().add(text);
                accessibilityManager.sendAccessibilityEvent(event);
            }
        }
    }

    void release() {
        released = true;
        cancelPendingSpeechTasks();
        lastShanText = "";
        lastShanTime = 0;
        isShanTtsSpeaking = false;
        if (shanTts != null) {
            try { shanTts.stop(); } catch (Exception ignored) { }
            try { shanTts.shutdown(); } catch (Exception ignored) { }
            shanTts = null;
        }
    }
}
