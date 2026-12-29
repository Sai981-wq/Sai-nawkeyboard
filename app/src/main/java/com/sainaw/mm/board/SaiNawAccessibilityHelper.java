package com.sainaw.mm.board;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.inputmethodservice.Keyboard;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.customview.widget.ExploreByTouchHelper;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SaiNawAccessibilityHelper extends ExploreByTouchHelper {
    private final Vibrator vibrator;
    private final boolean hasVibrator;
    private final AccessibilityManager accessibilityManager;
    private final Rect tempRect = new Rect();
    private final View hostView;
    private final ExecutorService hapticExecutor = Executors.newSingleThreadExecutor();

    private int keyInsetLeftPx;
    private int keyInsetTopPx;
    private int keyInsetRightPx;
    private int keyInsetBottomPx;
    private final int topTolerancePx;
    private final int sideTolerancePx;
    private final int bottomTolerancePx;
    private final int gapTolerancePx;

    private SaiNawLayoutManager layoutManager;
    private Keyboard currentKeyboard;
    private int currentLanguageId = 0;
    private boolean isCaps = false;
    private String lastEnterLabel = null;
    private boolean isMmPhoneticEnabled = true;
    private boolean isShanPhoneticEnabled = true;
    private volatile boolean vibrateOn = true;
    private volatile int vibrateStrength = 0;

    private OnAccessibilityKeyListener listener;
    private SaiNawPhoneticManager phoneticManager;
    private SaiNawEmojiManager emojiManager;
    private boolean isSymbols = false;
    private boolean isHoverActive = false;
    private boolean pendingInvalidate = false;

    private final Runnable invalidateTreeTask = () -> {
        if (!isHoverActive) {
            pendingInvalidate = false;
            invalidateRoot();
        }
    };

    public interface OnAccessibilityKeyListener {
        void onAccessibilityKeyClick(int primaryCode, Keyboard.Key key);
        boolean onAccessibilityKeyLongClick(int primaryCode, Keyboard.Key key);
        boolean shouldConsumeAccessibilityClick(int virtualViewId);
        String onCursorMoveAndGetText(boolean isForward, int granularity);
        void onCustomAnnounce(String text);
    }

    public SaiNawAccessibilityHelper(@NonNull View view, OnAccessibilityKeyListener listener,
                                     SaiNawPhoneticManager manager, SaiNawEmojiManager emojiManager) {
        super(view);
        this.hostView = view;
        this.listener = listener;
        this.phoneticManager = manager;
        this.emojiManager = emojiManager;
        Context ctx = view.getContext();
        this.vibrator = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        this.hasVibrator = (this.vibrator != null && this.vibrator.hasVibrator());
        this.accessibilityManager = (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);

        this.keyInsetLeftPx = SaiNawLayoutManager.dpToPx(ctx, SaiNawLayoutManager.DEFAULT_KEY_INSET_LEFT_DP);
        this.keyInsetTopPx = SaiNawLayoutManager.dpToPx(ctx, SaiNawLayoutManager.DEFAULT_KEY_INSET_TOP_DP);
        this.keyInsetRightPx = SaiNawLayoutManager.dpToPx(ctx, SaiNawLayoutManager.DEFAULT_KEY_INSET_RIGHT_DP);
        this.keyInsetBottomPx = SaiNawLayoutManager.dpToPx(ctx, SaiNawLayoutManager.DEFAULT_KEY_INSET_BOTTOM_DP);
        this.topTolerancePx = SaiNawLayoutManager.dpToPx(ctx, SaiNawLayoutManager.TOUCH_TOP_TOLERANCE_DP);
        this.sideTolerancePx = SaiNawLayoutManager.dpToPx(ctx, SaiNawLayoutManager.TOUCH_SIDE_TOLERANCE_DP);
        this.bottomTolerancePx = SaiNawLayoutManager.dpToPx(ctx, SaiNawLayoutManager.TOUCH_BOTTOM_TOLERANCE_DP);
        this.gapTolerancePx = SaiNawLayoutManager.dpToPx(ctx, SaiNawLayoutManager.TOUCH_GAP_TOLERANCE_DP);
    }

    public void setLayoutManager(SaiNawLayoutManager layoutManager) {
        this.layoutManager = layoutManager;
    }

    public void setKeyVisualInsetsPx(int leftPx, int topPx, int rightPx, int bottomPx) {
        int safeLeft = Math.max(0, leftPx);
        int safeTop = Math.max(0, topPx);
        int safeRight = Math.max(0, rightPx);
        int safeBottom = Math.max(0, bottomPx);
        if (this.keyInsetLeftPx == safeLeft && this.keyInsetTopPx == safeTop
                && this.keyInsetRightPx == safeRight && this.keyInsetBottomPx == safeBottom) {
            return;
        }
        this.keyInsetLeftPx = safeLeft;
        this.keyInsetTopPx = safeTop;
        this.keyInsetRightPx = safeRight;
        this.keyInsetBottomPx = safeBottom;
        pendingInvalidate = true;
        if (!isHoverActive) {
            hostView.removeCallbacks(invalidateTreeTask);
            hostView.post(invalidateTreeTask);
        }
    }

    public void loadHapticSettings(SharedPreferences prefs) {
        if (prefs == null) return;
        this.vibrateOn = prefs.getBoolean("vibrate_on", true);
        this.vibrateStrength = prefs.getInt("vibrate_strength", 0);
    }

    public void shutdown() {
        hostView.removeCallbacks(invalidateTreeTask);
        if (!hapticExecutor.isShutdown()) {
            hapticExecutor.shutdownNow();
        }
    }

    public boolean handleHoverEvent(@NonNull MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_HOVER_ENTER && isHoverActive) {
            MotionEvent syntheticExit = MotionEvent.obtain(event);
            syntheticExit.setAction(MotionEvent.ACTION_HOVER_EXIT);
            dispatchHoverEvent(syntheticExit);
            syntheticExit.recycle();
            isHoverActive = false;
        }
        if (action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_MOVE) {
            isHoverActive = true;
        } else if (action == MotionEvent.ACTION_HOVER_EXIT) {
            isHoverActive = false;
        }

        boolean handled = dispatchHoverEvent(event);

        if (action == MotionEvent.ACTION_HOVER_EXIT && pendingInvalidate) {
            hostView.removeCallbacks(invalidateTreeTask);
            hostView.post(invalidateTreeTask);
        }
        return handled;
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfoCompat info) {
        super.onInitializeAccessibilityNodeInfo(host, info);
        info.addAction(AccessibilityNodeInfoCompat.ACTION_NEXT_AT_MOVEMENT_GRANULARITY);
        info.addAction(AccessibilityNodeInfoCompat.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY);
        info.setMovementGranularities(AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER | AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_WORD);
    }

    @Override
    public boolean performAccessibilityAction(View host, int action, Bundle args) {
        if (action == AccessibilityNodeInfoCompat.ACTION_NEXT_AT_MOVEMENT_GRANULARITY ||
            action == AccessibilityNodeInfoCompat.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY) {
            if (listener != null) {
                boolean isForward = (action == AccessibilityNodeInfoCompat.ACTION_NEXT_AT_MOVEMENT_GRANULARITY);
                int granularity = args != null ? args.getInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT, AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER) : AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER;

                String traversed = listener.onCursorMoveAndGetText(isForward, granularity);
                if (traversed != null && !traversed.isEmpty()) {
                    ViewParent parent = host.getParent();
                    if (parent != null) {
                        AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_TEXT_TRAVERSED_AT_MOVEMENT_GRANULARITY);
                        event.setPackageName(host.getContext().getPackageName());
                        event.setClassName(host.getClass().getName());
                        event.setSource(host);
                        event.setMovementGranularity(granularity);
                        event.setAction(action);
                        event.getText().add(traversed);
                        event.setFromIndex(0);
                        event.setToIndex(traversed.length());
                        parent.requestSendAccessibilityEvent(host, event);
                    }
                    return true;
                }
            }
            return false;
        }
        return super.performAccessibilityAction(host, action, args);
    }

    public void setKeyboard(Keyboard keyboard, int languageId, boolean isCaps) {
        String enterLabel = null;
        if (keyboard != null) {
            List<Keyboard.Key> keys = keyboard.getKeys();
            if (keys != null) {
                for (Keyboard.Key key : keys) {
                    if (key != null && key.codes != null && key.codes.length > 0 && key.codes[0] == -4) {
                        enterLabel = (key.label != null) ? key.label.toString() : null;
                        break;
                    }
                }
            }
        }
        boolean enterChanged = (enterLabel == null ? lastEnterLabel != null : !enterLabel.equals(lastEnterLabel));
        if (this.currentKeyboard == keyboard && this.currentLanguageId == languageId
                && this.isCaps == isCaps && !enterChanged) {
            return;
        }

        this.currentKeyboard = keyboard;
        this.currentLanguageId = languageId;
        this.isCaps = isCaps;
        this.lastEnterLabel = enterLabel;

        this.isSymbols = false;
        if (keyboard != null) {
            List<Keyboard.Key> keys = keyboard.getKeys();
            if (keys != null) {
                for (Keyboard.Key key : keys) {
                    if (key != null && key.codes != null && key.codes.length > 0 && key.codes[0] == -6) {
                        this.isSymbols = true;
                        break;
                    }
                }
            }
        }

        pendingInvalidate = true;
        if (!isHoverActive) {
            hostView.removeCallbacks(invalidateTreeTask);
            hostView.post(invalidateTreeTask);
        }
    }

    public void setPhoneticEnabled(boolean mmEnabled, boolean shanEnabled) {
        this.isMmPhoneticEnabled = mmEnabled;
        this.isShanPhoneticEnabled = shanEnabled;
    }

    private boolean isNativeTalkBackText(String text) {
        if (text == null || text.trim().isEmpty()) return true;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= '\u1000' && c <= '\u109F') ||
                (c >= '\uAA60' && c <= '\uAA7F') ||
                (c >= '\uA9E0' && c <= '\uA9FF')) {
                return false;
            }
        }
        return true;
    }

    @Override
    protected int getVirtualViewAt(float x, float y) {
        if (currentKeyboard == null) return INVALID_ID;

        int touchX = (int) x - hostView.getPaddingLeft();
        int touchY = (int) y - hostView.getPaddingTop();

        if (layoutManager != null && layoutManager.getCurrentKeyboard() == currentKeyboard) {
            int idx = layoutManager.findKeyIndexAt(touchX, touchY);
            return idx >= 0 ? idx : INVALID_ID;
        }

        return getNearestKeyIndexFallback(touchX, touchY);
    }

    private int getNearestKeyIndexFallback(int x, int y) {
        if (currentKeyboard == null) return INVALID_ID;
        int idx = SaiNawLayoutManager.findNearestKeyBounded(
                currentKeyboard.getKeys(), x, y,
                topTolerancePx, sideTolerancePx, bottomTolerancePx, gapTolerancePx);
        return idx >= 0 ? idx : INVALID_ID;
    }

    @Override
    protected void getVisibleVirtualViews(List<Integer> virtualViewIds) {
        if (currentKeyboard == null) return;
        List<Keyboard.Key> keys = currentKeyboard.getKeys();
        if (keys == null) return;
        for (int i = 0; i < keys.size(); i++) {
            Keyboard.Key key = keys.get(i);
            if (SaiNawLayoutManager.isValidKey(key)) {
                virtualViewIds.add(i);
            }
        }
    }

    @Override
    protected void onPopulateNodeForVirtualView(int virtualViewId, @NonNull AccessibilityNodeInfoCompat node) {
        if (currentKeyboard == null) {
            node.setContentDescription("");
            tempRect.set(0, 0, 1, 1);
            node.setBoundsInParent(tempRect);
            return;
        }
        List<Keyboard.Key> keys = currentKeyboard.getKeys();
        if (keys == null || virtualViewId < 0 || virtualViewId >= keys.size()) {
            node.setContentDescription("");
            tempRect.set(0, 0, 1, 1);
            node.setBoundsInParent(tempRect);
            return;
        }
        Keyboard.Key key = keys.get(virtualViewId);
        if (!SaiNawLayoutManager.isValidKey(key)) {
            node.setContentDescription("");
            tempRect.set(0, 0, 1, 1);
            node.setBoundsInParent(tempRect);
            return;
        }

        String description = getKeyDescription(key);

        if (currentLanguageId == 2 && isShanPhoneticEnabled && !isNativeTalkBackText(description)) {
            node.setContentDescription("\u00A0");
        } else {
            node.setContentDescription(description);
        }

        node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK);
        node.setClickable(true);
        node.addAction(AccessibilityNodeInfoCompat.ACTION_LONG_CLICK);
        node.setLongClickable(true);

        node.addAction(AccessibilityNodeInfoCompat.ACTION_NEXT_AT_MOVEMENT_GRANULARITY);
        node.addAction(AccessibilityNodeInfoCompat.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY);
        node.setMovementGranularities(AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER | AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_WORD);

        int rawLeft = key.x + hostView.getPaddingLeft();
        int rawTop = key.y + hostView.getPaddingTop();
        int rawRight = rawLeft + key.width;
        int rawBottom = rawTop + key.height;

        int left = rawLeft + keyInsetLeftPx;
        int top = rawTop + keyInsetTopPx;
        int right = rawRight - keyInsetRightPx;
        int bottom = rawBottom - keyInsetBottomPx;

        if (right <= left) {
            left = rawLeft;
            right = rawRight;
        }
        if (bottom <= top) {
            top = rawTop;
            bottom = rawBottom;
        }

        if (right <= left || bottom <= top) {
            tempRect.set(0, 0, 1, 1);
        } else {
            tempRect.set(left, top, right, bottom);
        }
        node.setBoundsInParent(tempRect);
    }

    @Override
    protected void onPopulateEventForVirtualView(int virtualViewId, @NonNull AccessibilityEvent event) {
        super.onPopulateEventForVirtualView(virtualViewId, event);

        if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) {
            if (currentLanguageId == 2 && isShanPhoneticEnabled) {
                Keyboard.Key key = null;
                if (currentKeyboard != null && currentKeyboard.getKeys() != null && virtualViewId >= 0 && virtualViewId < currentKeyboard.getKeys().size()) {
                    key = currentKeyboard.getKeys().get(virtualViewId);
                }
                if (key != null && key.codes != null && key.codes.length > 0) {
                    String textToSpeak = getKeyDescription(key);
                    if (!isNativeTalkBackText(textToSpeak)) {
                        event.getText().clear();
                        event.setContentDescription("\u00A0");

                        if (listener != null) {
                            listener.onCustomAnnounce(textToSpeak);
                        }
                    }
                }
            }
        }
    }

    @Override
    protected boolean onPerformActionForVirtualView(int virtualViewId, int action, @Nullable Bundle arguments) {
        if (currentKeyboard == null) return false;

        if (action == AccessibilityNodeInfoCompat.ACTION_NEXT_AT_MOVEMENT_GRANULARITY ||
            action == AccessibilityNodeInfoCompat.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY) {
            if (listener != null) {
                boolean isForward = (action == AccessibilityNodeInfoCompat.ACTION_NEXT_AT_MOVEMENT_GRANULARITY);
                int granularity = AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER;
                if (arguments != null) {
                    granularity = arguments.getInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT, AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER);
                }

                String traversed = listener.onCursorMoveAndGetText(isForward, granularity);
                if (traversed != null && !traversed.isEmpty()) {
                    ViewParent parent = hostView.getParent();
                    if (parent != null) {
                        AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_TEXT_TRAVERSED_AT_MOVEMENT_GRANULARITY);
                        event.setPackageName(hostView.getContext().getPackageName());
                        event.setClassName(hostView.getClass().getName());
                        event.setSource(hostView, virtualViewId);
                        event.setMovementGranularity(granularity);
                        event.setAction(action);
                        event.getText().add(traversed);
                        event.setFromIndex(0);
                        event.setToIndex(traversed.length());
                        parent.requestSendAccessibilityEvent(hostView, event);
                    }
                    return true;
                }
            }
            return false;
        }

        if (action == AccessibilityNodeInfoCompat.ACTION_CLICK
                && listener != null
                && listener.shouldConsumeAccessibilityClick(virtualViewId)) {
            return true;
        }

        List<Keyboard.Key> keys = currentKeyboard.getKeys();
        if (keys == null || virtualViewId < 0 || virtualViewId >= keys.size()) return false;

        Keyboard.Key key = keys.get(virtualViewId);
        if (key == null || key.codes == null || key.codes.length == 0) return false;

        if (action == AccessibilityNodeInfoCompat.ACTION_CLICK) {
            forceHapticFeedbackAsync(key.codes[0]);
            if (listener != null) {
                listener.onAccessibilityKeyClick(key.codes[0], key);
            }
            return true;
        } else if (action == AccessibilityNodeInfoCompat.ACTION_LONG_CLICK) {
            int emojiCode = resolveEmojiCode(key);
            if (emojiCode != 0 && emojiManager != null) {
                String desc = emojiManager.getMmDescription(emojiCode);
                if (desc != null) {
                    performLongPressFeedbackAsync();
                    announceTextImmediate(desc);
                    return true;
                }
            }
            if (listener != null && listener.onAccessibilityKeyLongClick(key.codes[0], key)) {
                performLongPressFeedbackAsync();
                return true;
            }
        }
        return false;
    }

    private void announceTextImmediate(String text) {
        if (listener != null) {
            listener.onCustomAnnounce(text);
        } else if (accessibilityManager != null && accessibilityManager.isEnabled()) {
            AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_ANNOUNCEMENT);
            event.getText().add(text);
            accessibilityManager.sendAccessibilityEvent(event);
        }
    }

    private int resolveEmojiCode(Keyboard.Key key) {
        int code = key.codes[0];
        if (emojiManager != null && emojiManager.hasDescription(code)) {
            return code;
        }
        if (key.label != null && key.label.length() > 0 && emojiManager != null) {
            int labelCode = Character.codePointAt(key.label, 0);
            if (emojiManager.hasDescription(labelCode)) {
                return labelCode;
            }
        }
        return 0;
    }

    private void performLongPressFeedbackAsync() {
        if (!hasVibrator || !vibrateOn || hapticExecutor.isShutdown()) return;
        final int strength = vibrateStrength;
        hapticExecutor.execute(() -> {
            try {
                long duration = 80;
                int amplitude = VibrationEffect.DEFAULT_AMPLITUDE;
                if (strength == 1) { duration = 40; amplitude = 100; }
                else if (strength == 2) { duration = 80; amplitude = 180; }
                else if (strength == 3) { duration = 120; amplitude = 255; }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(duration, strength == 0 ? VibrationEffect.DEFAULT_AMPLITUDE : amplitude));
                } else {
                    vibrator.vibrate(duration);
                }
            } catch (Exception ignored) { }
        });
    }

    private void forceHapticFeedbackAsync(final int keyCode) {
        if (!hasVibrator || !vibrateOn || hapticExecutor.isShutdown()) return;
        final int strength = vibrateStrength;
        hapticExecutor.execute(() -> {
            try {
                boolean isSpecial = (keyCode == -5 || keyCode == 32 || keyCode == -4 || keyCode == 10);
                long duration = isSpecial ? 50 : 35;
                int amplitude = isSpecial ? 255 : 180;

                if (strength == 1) { duration = 20; amplitude = 80; }
                else if (strength == 2) { duration = 40; amplitude = 150; }
                else if (strength == 3) { duration = 60; amplitude = 255; }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (strength == 0) {
                        int effectId = isSpecial ? VibrationEffect.EFFECT_HEAVY_CLICK : VibrationEffect.EFFECT_CLICK;
                        vibrator.vibrate(VibrationEffect.createPredefined(effectId));
                    } else {
                        vibrator.vibrate(VibrationEffect.createOneShot(duration, amplitude));
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(duration, amplitude));
                } else {
                    vibrator.vibrate(duration);
                }
            } catch (Exception ignored) { }
        });
    }

    private String getKeyDescription(Keyboard.Key key) {
        int code = key.codes[0];
        if (code == -4) return (key.label != null && key.label.length() > 0) ? key.label.toString() : "Enter";

        boolean checkPhonetic = (currentLanguageId == 1 && isMmPhoneticEnabled) || (currentLanguageId == 2 && isShanPhoneticEnabled);
        if (checkPhonetic) {
            String phonetic = phoneticManager.getPronunciation(code);
            if (phonetic != null && !phonetic.equals(String.valueOf((char) code))) return phonetic;
        }

        if (code == -5) return "Delete";
        if (code == -1) return isSymbols ? (isCaps ? "Symbols" : "More Symbols") : (isCaps ? "Shift On" : "Shift");
        if (code == 32) return "Space";
        if (code == -2) return "Symbol Keyboard";
        if (code == -6) return "Alphabet Keyboard";
        if (code == -7) return "Emoji";
        if (code == -101) return "Switch Language";
        if (code == -10) return "Voice Typing";
        if (code == -100) return "";
        if (code == -102 || code == -104 || code == -105) {
            if (key.label != null && "⬅️".equals(key.label.toString())) return "Previous Emoji Page";
            return "Next Emoji Page";
        }
        if (code == -103) return "Previous Emoji Page";

        String label = (key.label != null) ? key.label.toString() : ((key.text != null) ? key.text.toString() : null);
        boolean isShanOrMyanmar = (currentLanguageId == 1 || currentLanguageId == 2);
        if (!isShanOrMyanmar && isCaps && label != null && label.length() == 1 && Character.isLetter(label.charAt(0))) {
            return "Capital " + label;
        }
        return label != null ? label : "Unlabeled Key";
    }
}

