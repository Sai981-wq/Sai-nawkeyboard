package com.sainaw.mm.board;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.inputmethodservice.Keyboard;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import java.util.List;

public class SaiNawTouchHandler {
    private static final int HOVER_SAMPLE_CAPACITY = 12;
    private static final long RECENT_MOTION_WINDOW_MS = 130L;
    private static final long FAST_SWIPE_MAX_DURATION_MS = 260L;
    private static final long MIN_DWELL_AFTER_UPWARD_SWIPE_MS = 140L;
    private static final long MIN_DWELL_AFTER_FAST_SLIDE_MS = 110L;
    private static final float FLICK_SPEED_DP_PER_SEC = 300f;

    private static final long HOVER_TIMER_SAME_KEY_MS = 350L;
    private static final long HOVER_TIMER_LAYOUT_SWITCH_MS = 450L;
    private static final long HOVER_TIMER_ADJACENT_KEY_MS = 180L;

    private final SaiNawKeyboardService service;
    private final SaiNawLayoutManager layoutManager;
    private final SaiNawFeedbackManager feedbackManager;
    private final SaiNawLabelManager labelManager;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final float density;
    private final float strongUpwardSwipePx;
    private final float moderateUpwardSwipePx;
    private final float fastUpwardTotalPx;
    private final float strongSlideDistPx;
    private final float fastSlideDistPx;
    private final float flickMinDistPx;
    private final float topRowZonePx;
    private final float topRowUpwardPx;
    private final float topRowTotalUpwardPx;

    private final float[] sampleX = new float[HOVER_SAMPLE_CAPACITY];
    private final float[] sampleY = new float[HOVER_SAMPLE_CAPACITY];
    private final long[] sampleTime = new long[HOVER_SAMPLE_CAPACITY];
    private int sampleHead = 0;
    private int sampleCount = 0;

    private float hoverEnterX = 0f;
    private float hoverEnterY = 0f;
    private long hoverEnterTime = 0L;
    private long lastKeyEnterTime = 0L;
    private int keysVisitedInSession = 0;

    private boolean isLiftToType = true;
    private int lastHoverKeyIndex = -1;
    private boolean isLongPressHandled = false;
    private boolean isDeleteActive = false;
    private int currentEmojiCode = 0;

    private boolean pendingHoverExitConsume = false;
    private boolean lastHoverExitChangedLayout = false;
    private int lastHoverExitVirtualId = -1;
    private long lastHoverExitHandledMs = 0L;

    private final Runnable spaceLongPressTask;
    private final Runnable shiftLongPressTask;
    private final Runnable emojiLongPressTask;
    private final Runnable deleteStartTask;
    private final Runnable deleteLoopTask;
    private final Runnable enterLongPressTask;

    public SaiNawTouchHandler(SaiNawKeyboardService service,
                              SaiNawLayoutManager layoutManager,
                              SaiNawFeedbackManager feedbackManager,
                              SaiNawLabelManager labelManager) {
        this.service = service;
        this.layoutManager = layoutManager;
        this.feedbackManager = feedbackManager;
        this.labelManager = labelManager;

        this.density = service.getResources().getDisplayMetrics().density;
        this.strongUpwardSwipePx = 24f * density;
        this.moderateUpwardSwipePx = 16f * density;
        this.fastUpwardTotalPx = 24f * density;
        this.strongSlideDistPx = 30f * density;
        this.fastSlideDistPx = 22f * density;
        this.flickMinDistPx = 16f * density;
        this.topRowZonePx = 48f * density;
        this.topRowUpwardPx = 6f * density;
        this.topRowTotalUpwardPx = 18f * density;

        this.spaceLongPressTask = () -> {
            isLongPressHandled = true;
            feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_LONG_PRESS);
            showImePicker();
        };
        this.shiftLongPressTask = () -> {
            isLongPressHandled = true;
            feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_LONG_PRESS);
            lockShift();
        };
        this.enterLongPressTask = () -> {
            isLongPressHandled = true;
            feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_LONG_PRESS);
            openSettings();
        };
        this.emojiLongPressTask = () -> {
            if (currentEmojiCode != 0 && labelManager != null) {
                String desc = labelManager.getEmojiDescription(currentEmojiCode);
                if (desc != null) {
                    isLongPressHandled = true;
                    feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_LONG_PRESS);
                    service.announceText(desc);
                }
            }
        };
        this.deleteLoopTask = new Runnable() {
            @Override
            public void run() {
                if (isDeleteActive) {
                    feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_TYPE);
                    service.handleInput(-5, null);
                    handler.postDelayed(this, 100);
                }
            }
        };
        this.deleteStartTask = () -> {
            isLongPressHandled = true;
            isDeleteActive = true;
            handler.post(deleteLoopTask);
        };
    }

    private void showImePicker() {
        InputMethodManager imeManager = (InputMethodManager) service.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imeManager != null) imeManager.showInputMethodPicker();
    }

    private void lockShift() {
        layoutManager.isCapsLocked = true;
        layoutManager.isCaps = true;
        layoutManager.updateKeyboardLayout();
        service.announceText("Shift Locked");
    }

    private void openSettings() {
        Intent intent = new Intent(service, SettingsActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        service.startActivity(intent);
    }

    private void scheduleLongPress(Keyboard.Key key, int primaryCode, long deleteDelayMs) {
        if (primaryCode == 32) {
            handler.postDelayed(spaceLongPressTask, 1500);
        } else if (primaryCode == -5) {
            handler.postDelayed(deleteStartTask, deleteDelayMs);
        } else if (primaryCode == -1) {
            handler.postDelayed(shiftLongPressTask, 1200);
        } else if (primaryCode == -4) {
            handler.postDelayed(enterLongPressTask, 3000);
        } else if (labelManager != null) {
            Keyboard.Key target = (key != null) ? key : findKeyByCode(primaryCode);
            int resolvedEmojiCode = labelManager.resolveEmojiCode(target);
            if (resolvedEmojiCode != 0) {
                currentEmojiCode = resolvedEmojiCode;
                handler.postDelayed(emojiLongPressTask, 1000);
            }
        }
    }

    public void loadSettings(SharedPreferences prefs) {
        isLiftToType = prefs.getBoolean("lift_to_type", true);
        if (!isLiftToType) clearHoverExitTimer();
    }

    public void handleStandardPress(int primaryCode) {
        cancelAllLongPress();
        scheduleLongPress(null, primaryCode, 600L);
    }

    public boolean performLongPressAction(int primaryCode) {
        if (primaryCode == 32) { showImePicker(); return true; }
        if (primaryCode == -1) { lockShift(); return true; }
        if (primaryCode == -4) { openSettings(); return true; }
        return false;
    }

    public boolean isLongPressHandled() {
        return isLongPressHandled;
    }

    private static boolean isLayoutChangingKey(int code) {
        return code == -101 || code == -1 || code == -2 || code == -6
                || code == -7 || code == -102 || code == -103 || code == -104 || code == -105;
    }

    private void armHoverExitTimer(int virtualViewId, boolean changedLayout) {
        pendingHoverExitConsume = true;
        lastHoverExitVirtualId = virtualViewId;
        lastHoverExitChangedLayout = changedLayout;
        lastHoverExitHandledMs = SystemClock.uptimeMillis();
    }

    private void clearHoverExitTimer() {
        pendingHoverExitConsume = false;
        lastHoverExitChangedLayout = false;
        lastHoverExitVirtualId = -1;
        lastHoverExitHandledMs = 0L;
    }

    public boolean consumeHoverOwnedClick(int virtualViewId) {
        if (!pendingHoverExitConsume) return false;
        long elapsed = SystemClock.uptimeMillis() - lastHoverExitHandledMs;
        int handledId = lastHoverExitVirtualId;
        boolean changedLayout = lastHoverExitChangedLayout;
        clearHoverExitTimer();

        if (changedLayout && elapsed <= HOVER_TIMER_LAYOUT_SWITCH_MS) return true;
        if (virtualViewId == handledId && elapsed <= HOVER_TIMER_SAME_KEY_MS) return true;
        return elapsed <= HOVER_TIMER_ADJACENT_KEY_MS;
    }

    public boolean consumeHoverOwnedTouch() {
        if (!pendingHoverExitConsume) return false;
        long elapsed = SystemClock.uptimeMillis() - lastHoverExitHandledMs;
        long window = lastHoverExitChangedLayout ? HOVER_TIMER_LAYOUT_SWITCH_MS : HOVER_TIMER_SAME_KEY_MS;
        clearHoverExitTimer();
        return elapsed <= window;
    }

    private Keyboard.Key findKeyByCode(int primaryCode) {
        List<Keyboard.Key> keys = layoutManager.getCurrentKeys();
        if (keys == null) return null;
        for (Keyboard.Key k : keys) {
            if (k != null && k.codes != null && k.codes.length > 0 && k.codes[0] == primaryCode) {
                return k;
            }
        }
        return null;
    }

    private void resetHoverTracking() {
        sampleHead = 0;
        sampleCount = 0;
        hoverEnterX = 0f;
        hoverEnterY = 0f;
        hoverEnterTime = 0L;
        lastKeyEnterTime = 0L;
        keysVisitedInSession = 0;
    }

    private void recordHoverSample(float rawX, float rawY, long eventTime) {
        sampleX[sampleHead] = rawX;
        sampleY[sampleHead] = rawY;
        sampleTime[sampleHead] = eventTime;
        sampleHead = (sampleHead + 1) % HOVER_SAMPLE_CAPACITY;
        if (sampleCount < HOVER_SAMPLE_CAPACITY) sampleCount++;
    }

    private boolean isSwipeOrEdgeExit(float rawX, float rawY, long exitTime, View hostView) {
        if (rawY < 0f || rawX < 0f) return true;
        if (hostView != null) {
            int width = hostView.getWidth();
            int height = hostView.getHeight();
            if ((width > 0 && rawX > width) || (height > 0 && rawY > height)) return true;
        }
        if (sampleCount == 0) return false;

        int latestIdx = (sampleHead - 1 + HOVER_SAMPLE_CAPACITY) % HOVER_SAMPLE_CAPACITY;
        int refIdx = latestIdx;
        for (int i = 0; i < sampleCount; i++) {
            int idx = (sampleHead - 1 - i + HOVER_SAMPLE_CAPACITY) % HOVER_SAMPLE_CAPACITY;
            if (exitTime - sampleTime[idx] <= RECENT_MOTION_WINDOW_MS) refIdx = idx;
            else break;
        }

        float recentDx = rawX - sampleX[refIdx];
        float recentDy = rawY - sampleY[refIdx];
        long recentDt = Math.max(1L, exitTime - sampleTime[refIdx]);
        float recentDist = (float) Math.hypot(recentDx, recentDy);

        float totalDx = rawX - hoverEnterX;
        float totalDy = rawY - hoverEnterY;
        long totalDuration = Math.max(1L, exitTime - hoverEnterTime);
        long dwellOnExitKey = Math.max(0L, exitTime - lastKeyEnterTime);

        if (rawY < topRowZonePx
                && (recentDy < -topRowUpwardPx || (keysVisitedInSession >= 2 && totalDy < -topRowTotalUpwardPx))
                && dwellOnExitKey < 180L) return true;

        if (recentDy < -strongUpwardSwipePx) return true;
        if (recentDy < -moderateUpwardSwipePx && dwellOnExitKey < MIN_DWELL_AFTER_UPWARD_SWIPE_MS) return true;
        if (totalDuration < FAST_SWIPE_MAX_DURATION_MS
                && totalDy < -fastUpwardTotalPx
                && Math.abs(totalDy) >= Math.abs(totalDx)) return true;

        if (recentDist > strongSlideDistPx) return true;
        if (recentDist > fastSlideDistPx && dwellOnExitKey < MIN_DWELL_AFTER_FAST_SLIDE_MS) return true;

        float speedDpPerSec = (recentDist / density) * 1000f / recentDt;
        if (recentDist > flickMinDistPx
                && speedDpPerSec > FLICK_SPEED_DP_PER_SEC
                && dwellOnExitKey < MIN_DWELL_AFTER_FAST_SLIDE_MS) return true;

        return keysVisitedInSession >= 3
                && totalDuration < FAST_SWIPE_MAX_DURATION_MS
                && dwellOnExitKey < MIN_DWELL_AFTER_FAST_SLIDE_MS;
    }

    public void handleHover(MotionEvent event) {
        List<Keyboard.Key> keys = layoutManager.getCurrentKeys();
        if (!isLiftToType || keys == null || keys.isEmpty()) {
            lastHoverKeyIndex = -1;
            resetHoverTracking();
            clearHoverExitTimer();
            return;
        }

        int action = event.getActionMasked();
        View hostView = service.getKeyboardView();
        float rawX = event.getX();
        float rawY = event.getY();
        long eventTime = event.getEventTime();

        float keyX = rawX;
        float keyY = rawY;
        if (hostView != null) {
            keyX -= hostView.getPaddingLeft();
            keyY -= hostView.getPaddingTop();
        }

        switch (action) {
            case MotionEvent.ACTION_HOVER_ENTER:
                clearHoverExitTimer();
                cancelAllLongPress();
                lastHoverKeyIndex = -1;
                resetHoverTracking();
                hoverEnterX = rawX;
                hoverEnterY = rawY;
                hoverEnterTime = eventTime;
                lastKeyEnterTime = eventTime;
                recordHoverSample(rawX, rawY, eventTime);
                // fall through
            case MotionEvent.ACTION_HOVER_MOVE:
                if (action == MotionEvent.ACTION_HOVER_MOVE) {
                    if (sampleCount == 0) {
                        hoverEnterX = rawX;
                        hoverEnterY = rawY;
                        hoverEnterTime = eventTime;
                        lastKeyEnterTime = eventTime;
                    }
                    recordHoverSample(rawX, rawY, eventTime);
                }

                int newKeyIndex = layoutManager.findKeyIndexAt((int) keyX, (int) keyY);
                if (newKeyIndex != lastHoverKeyIndex) {
                    cancelAllLongPress();
                    lastHoverKeyIndex = newKeyIndex;
                    lastKeyEnterTime = eventTime;
                    if (newKeyIndex >= 0) keysVisitedInSession++;

                    if (newKeyIndex >= 0 && newKeyIndex < keys.size()) {
                        Keyboard.Key key = keys.get(newKeyIndex);
                        if (SaiNawLayoutManager.isValidKey(key)) {
                            feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_FOCUS);
                            scheduleLongPress(key, key.codes[0], 1200L);
                        }
                    }
                }
                break;

            case MotionEvent.ACTION_HOVER_EXIT:
                boolean wasLongPress = isLongPressHandled;
                int exitKeyIndex = lastHoverKeyIndex;
                boolean suppressAsSwipe = isSwipeOrEdgeExit(rawX, rawY, eventTime, hostView);

                cancelAllLongPress();
                lastHoverKeyIndex = -1;
                resetHoverTracking();

                if (suppressAsSwipe || keyY < -12) {
                    if (exitKeyIndex >= 0) armHoverExitTimer(exitKeyIndex, false);
                    service.stopSpeech();
                    return;
                }
                if (wasLongPress) {
                    if (exitKeyIndex >= 0) armHoverExitTimer(exitKeyIndex, false);
                    return;
                }
                if (exitKeyIndex >= 0 && exitKeyIndex < keys.size()) {
                    Keyboard.Key key = keys.get(exitKeyIndex);
                    if (SaiNawLayoutManager.isValidKey(key)) {
                        int code = key.codes[0];
                        armHoverExitTimer(exitKeyIndex, isLayoutChangingKey(code));
                        feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_TYPE);
                        service.stopSpeech();
                        service.handleInput(code, key);
                    }
                }
                break;
        }
    }

    public void cancelAllLongPress() {
        isLongPressHandled = false;
        isDeleteActive = false;
        currentEmojiCode = 0;
        handler.removeCallbacks(spaceLongPressTask);
        handler.removeCallbacks(deleteStartTask);
        handler.removeCallbacks(deleteLoopTask);
        handler.removeCallbacks(shiftLongPressTask);
        handler.removeCallbacks(emojiLongPressTask);
        handler.removeCallbacks(enterLongPressTask);
    }

    public void reset() {
        lastHoverKeyIndex = -1;
        resetHoverTracking();
        cancelAllLongPress();
    }
}

