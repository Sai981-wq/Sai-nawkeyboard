package com.sainaw.mm.board;

import android.content.Context;
import android.graphics.Rect;
import android.inputmethodservice.Keyboard;
import android.os.Bundle;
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

public class SaiNawAccessibilityHelper extends ExploreByTouchHelper {
    private final AccessibilityManager accessibilityManager;
    private final Rect tempRect = new Rect();
    private final View hostView;
    private final SaiNawFeedbackManager feedbackManager;
    private final SaiNawLabelManager labelManager;
    private final OnAccessibilityKeyListener listener;

    private final int keyInsetLeftPx;
    private final int keyInsetTopPx;
    private final int keyInsetRightPx;
    private final int keyInsetBottomPx;
    private final int topTolerancePx;
    private final int sideTolerancePx;
    private final int bottomTolerancePx;
    private final int gapTolerancePx;

    private SaiNawLayoutManager layoutManager;
    private Keyboard currentKeyboard;
    private int currentLanguageId = 0;
    private boolean isCaps = false;
    private boolean isSymbols = false;
    private String lastEnterLabel = null;
    private boolean isMmPhoneticEnabled = true;
    private boolean isShanPhoneticEnabled = true;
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

    public SaiNawAccessibilityHelper(@NonNull View view,
                                     OnAccessibilityKeyListener listener,
                                     SaiNawLabelManager labelManager,
                                     SaiNawFeedbackManager feedbackManager) {
        super(view);
        this.hostView = view;
        this.listener = listener;
        this.labelManager = labelManager;
        this.feedbackManager = feedbackManager;
        Context ctx = view.getContext();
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

    public void shutdown() {
        hostView.removeCallbacks(invalidateTreeTask);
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
        info.setMovementGranularities(AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER
                | AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_WORD);
    }

    @Override
    public boolean performAccessibilityAction(View host, int action, Bundle args) {
        if (action == AccessibilityNodeInfoCompat.ACTION_NEXT_AT_MOVEMENT_GRANULARITY
                || action == AccessibilityNodeInfoCompat.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY) {
            return dispatchTraversalEvent(host, View.NO_ID, action, args);
        }
        return super.performAccessibilityAction(host, action, args);
    }

    private boolean dispatchTraversalEvent(View host, int virtualViewId, int action, @Nullable Bundle args) {
        if (listener == null) return false;
        boolean isForward = (action == AccessibilityNodeInfoCompat.ACTION_NEXT_AT_MOVEMENT_GRANULARITY);
        int granularity = (args != null)
                ? args.getInt(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT,
                        AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER)
                : AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER;

        String traversed = listener.onCursorMoveAndGetText(isForward, granularity);
        if (traversed == null || traversed.isEmpty()) return false;

        ViewParent parent = host.getParent();
        if (parent != null) {
            AccessibilityEvent event = AccessibilityEvent.obtain(
                    AccessibilityEvent.TYPE_VIEW_TEXT_TRAVERSED_AT_MOVEMENT_GRANULARITY);
            event.setPackageName(host.getContext().getPackageName());
            event.setClassName(host.getClass().getName());
            if (virtualViewId == View.NO_ID) event.setSource(host);
            else event.setSource(host, virtualViewId);
            event.setMovementGranularity(granularity);
            event.setAction(action);
            event.getText().add(traversed);
            event.setFromIndex(0);
            event.setToIndex(traversed.length());
            parent.requestSendAccessibilityEvent(host, event);
        }
        return true;
    }

    public void setKeyboard(Keyboard keyboard, int languageId, boolean isCaps) {
        String enterLabel = null;
        if (keyboard != null && keyboard.getKeys() != null) {
            for (Keyboard.Key key : keyboard.getKeys()) {
                if (key != null && key.codes != null && key.codes.length > 0 && key.codes[0] == -4) {
                    enterLabel = (key.label != null) ? key.label.toString() : null;
                    break;
                }
            }
        }
        boolean symbolsNow = (layoutManager != null && layoutManager.isSymbols);
        boolean enterChanged = (enterLabel == null ? lastEnterLabel != null : !enterLabel.equals(lastEnterLabel));
        if (this.currentKeyboard == keyboard
                && this.currentLanguageId == languageId
                && this.isCaps == isCaps
                && this.isSymbols == symbolsNow
                && !enterChanged) {
            return;
        }

        this.currentKeyboard = keyboard;
        this.currentLanguageId = languageId;
        this.isCaps = isCaps;
        this.isSymbols = symbolsNow;
        this.lastEnterLabel = enterLabel;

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

    @Override
    protected int getVirtualViewAt(float x, float y) {
        if (currentKeyboard == null) return INVALID_ID;
        int touchX = (int) x - hostView.getPaddingLeft();
        int touchY = (int) y - hostView.getPaddingTop();

        if (layoutManager != null && layoutManager.getCurrentKeyboard() == currentKeyboard) {
            int idx = layoutManager.findKeyIndexAt(touchX, touchY);
            return idx >= 0 ? idx : INVALID_ID;
        }
        int idx = SaiNawLayoutManager.findNearestKeyBounded(
                currentKeyboard.getKeys(), touchX, touchY,
                topTolerancePx, sideTolerancePx, bottomTolerancePx, gapTolerancePx);
        return idx >= 0 ? idx : INVALID_ID;
    }

    @Override
    protected void getVisibleVirtualViews(List<Integer> virtualViewIds) {
        if (currentKeyboard == null || currentKeyboard.getKeys() == null) return;
        List<Keyboard.Key> keys = currentKeyboard.getKeys();
        for (int i = 0; i < keys.size(); i++) {
            if (SaiNawLayoutManager.isValidKey(keys.get(i))) {
                virtualViewIds.add(i);
            }
        }
    }

    @Override
    protected void onPopulateNodeForVirtualView(int virtualViewId, @NonNull AccessibilityNodeInfoCompat node) {
        Keyboard.Key key = getKeyAt(virtualViewId);
        if (!SaiNawLayoutManager.isValidKey(key)) {
            node.setContentDescription("");
            tempRect.set(0, 0, 1, 1);
            node.setBoundsInParent(tempRect);
            return;
        }

        String description = getKeyDescription(key);
        if (currentLanguageId == 2 && isShanPhoneticEnabled
                && KeyboardUtils.containsMyanmarOrShanScript(description)) {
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
        node.setMovementGranularities(AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER
                | AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_WORD);

        int rawLeft = key.x + hostView.getPaddingLeft();
        int rawTop = key.y + hostView.getPaddingTop();
        int rawRight = rawLeft + key.width;
        int rawBottom = rawTop + key.height;

        int left = rawLeft + keyInsetLeftPx;
        int top = rawTop + keyInsetTopPx;
        int right = rawRight - keyInsetRightPx;
        int bottom = rawBottom - keyInsetBottomPx;

        if (right <= left) { left = rawLeft; right = rawRight; }
        if (bottom <= top) { top = rawTop; bottom = rawBottom; }

        if (right <= left || bottom <= top) tempRect.set(0, 0, 1, 1);
        else tempRect.set(left, top, right, bottom);
        node.setBoundsInParent(tempRect);
    }

    @Override
    protected void onPopulateEventForVirtualView(int virtualViewId, @NonNull AccessibilityEvent event) {
        super.onPopulateEventForVirtualView(virtualViewId, event);
        if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED
                && currentLanguageId == 2 && isShanPhoneticEnabled) {
            Keyboard.Key key = getKeyAt(virtualViewId);
            if (SaiNawLayoutManager.isValidKey(key)) {
                String textToSpeak = getKeyDescription(key);
                if (KeyboardUtils.containsMyanmarOrShanScript(textToSpeak)) {
                    event.getText().clear();
                    event.setContentDescription("\u00A0");
                    if (listener != null) listener.onCustomAnnounce(textToSpeak);
                }
            }
        }
    }

    @Override
    protected boolean onPerformActionForVirtualView(int virtualViewId, int action, @Nullable Bundle arguments) {
        if (currentKeyboard == null) return false;

        if (action == AccessibilityNodeInfoCompat.ACTION_NEXT_AT_MOVEMENT_GRANULARITY
                || action == AccessibilityNodeInfoCompat.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY) {
            return dispatchTraversalEvent(hostView, virtualViewId, action, arguments);
        }

        if (action == AccessibilityNodeInfoCompat.ACTION_CLICK
                && listener != null
                && listener.shouldConsumeAccessibilityClick(virtualViewId)) {
            return true;
        }

        Keyboard.Key key = getKeyAt(virtualViewId);
        if (!SaiNawLayoutManager.isValidKey(key)) return false;

        if (action == AccessibilityNodeInfoCompat.ACTION_CLICK) {
            if (feedbackManager != null) feedbackManager.playClickHaptic(key.codes[0]);
            if (listener != null) listener.onAccessibilityKeyClick(key.codes[0], key);
            return true;
        } else if (action == AccessibilityNodeInfoCompat.ACTION_LONG_CLICK) {
            int emojiCode = labelManager != null ? labelManager.resolveEmojiCode(key) : 0;
            if (emojiCode != 0) {
                String desc = labelManager.getEmojiDescription(emojiCode);
                if (desc != null) {
                    if (feedbackManager != null) feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_LONG_PRESS);
                    announceTextImmediate(desc);
                    return true;
                }
            }
            if (listener != null && listener.onAccessibilityKeyLongClick(key.codes[0], key)) {
                if (feedbackManager != null) feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_LONG_PRESS);
                return true;
            }
        }
        return false;
    }

    private Keyboard.Key getKeyAt(int index) {
        if (currentKeyboard == null || currentKeyboard.getKeys() == null) return null;
        List<Keyboard.Key> keys = currentKeyboard.getKeys();
        return (index >= 0 && index < keys.size()) ? keys.get(index) : null;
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

    private String getKeyDescription(Keyboard.Key key) {
        int code = key.codes[0];
        if (code == -4) return (key.label != null && key.label.length() > 0) ? key.label.toString() : "Enter";

        boolean checkPhonetic = (currentLanguageId == 1 && isMmPhoneticEnabled)
                || (currentLanguageId == 2 && isShanPhoneticEnabled);
        if (checkPhonetic && labelManager != null) {
            String phonetic = labelManager.getPronunciation(code);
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

