package com.sainaw.mm.board;

import android.content.ComponentCallbacks2;
import android.content.SharedPreferences;
import android.inputmethodservice.InputMethodService;
import android.inputmethodservice.Keyboard;
import android.inputmethodservice.KeyboardView;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import androidx.annotation.NonNull;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import java.text.Normalizer;

public class SaiNawKeyboardService extends InputMethodService implements KeyboardView.OnKeyboardActionListener {
    private static final int KEYCODE_EMOJI = -7;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private SaiNawFeedbackManager feedbackManager;
    private SaiNawLayoutManager layoutManager;
    private SaiNawTouchHandler touchHandler;
    private SaiNawAccessibilityHelper accessibilityHelper;
    private SaiNawTextProcessor textProcessor;
    private SaiNawLabelManager labelManager;
    private SaiNawEchoController echoController;
    private SaiNawCandidateController candidateController;

    private KeyboardView keyboardView;
    private boolean hasTextSelection = false;
    private boolean autoCapsEnabled = true;
    private boolean manualShiftOverride = false;
    private boolean isCurrentDarkTheme = false;

    private ShanVoiceBells voiceBells;
    private ShanVoiceInput shanVoiceInput;
    private MyanmarOfflineVoiceInput myanmarOfflineVoiceInput;
    private SystemVoiceInput systemVoiceInput;
    private int voiceLanguageId = -1;

    @Override
    public View onCreateInputView() {
        if (echoController != null) echoController.release();
        if (systemVoiceInput != null) systemVoiceInput.destroy();
        if (touchHandler != null) touchHandler.cancelAllLongPress();
        if (accessibilityHelper != null) accessibilityHelper.shutdown();
        if (feedbackManager != null) feedbackManager.release();
        if (shanVoiceInput != null) shanVoiceInput.destroy();
        if (myanmarOfflineVoiceInput != null) myanmarOfflineVoiceInput.cancelForInputLoss();

        feedbackManager = new SaiNawFeedbackManager(this);
        layoutManager = new SaiNawLayoutManager(this);
        labelManager = new SaiNawLabelManager(this);
        touchHandler = new SaiNawTouchHandler(this, layoutManager, feedbackManager, labelManager);
        textProcessor = new SaiNawTextProcessor();

        AccessibilityManager accessibilityManager =
                (AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
        echoController = new SaiNawEchoController(this, handler, accessibilityManager);
        systemVoiceInput = new SystemVoiceInput(this, handler);

        SharedPreferences prefs = KeyboardUtils.getSafePrefs(this);
        feedbackManager.loadSettings(prefs);
        touchHandler.loadSettings(prefs);
        layoutManager.initKeyboards(prefs);
        labelManager.setLanguageId(layoutManager.currentLanguageId);
        echoController.loadSettings(prefs);
        autoCapsEnabled = prefs.getBoolean("auto_caps", true);

        isCurrentDarkTheme = prefs.getBoolean("dark_theme", false);
        View layout = getLayoutInflater().inflate(
                isCurrentDarkTheme ? R.layout.input_view_dark : R.layout.input_view, null);
        keyboardView = layout.findViewById(R.id.keyboard_view);

        if (candidateController == null) {
            candidateController = new SaiNawCandidateController(this, handler);
        }
        candidateController.bindView(layout.findViewById(R.id.candidates_container), isCurrentDarkTheme);

        if (voiceBells == null) voiceBells = new ShanVoiceBells(this);
        shanVoiceInput = new ShanVoiceInput(this, voiceBells);
        if (myanmarOfflineVoiceInput == null) {
            myanmarOfflineVoiceInput = new MyanmarOfflineVoiceInput(this, voiceBells);
        }

        keyboardView.setOnKeyboardActionListener(this);
        accessibilityHelper = new SaiNawAccessibilityHelper(keyboardView, new SaiNawAccessibilityHelper.OnAccessibilityKeyListener() {
            @Override
            public void onAccessibilityKeyClick(int primaryCode, Keyboard.Key key) {
                handleInput(primaryCode, key);
            }
            @Override
            public boolean onAccessibilityKeyLongClick(int primaryCode, Keyboard.Key key) {
                return touchHandler != null && touchHandler.performLongPressAction(primaryCode);
            }
            @Override
            public boolean shouldConsumeAccessibilityClick(int virtualViewId) {
                return touchHandler != null && touchHandler.consumeHoverOwnedClick(virtualViewId);
            }
            @Override
            public String onCursorMoveAndGetText(boolean isForward, int granularity) {
                return moveCursorNativelyAndGetText(isForward, granularity);
            }
            @Override
            public void onCustomAnnounce(String text) {
                announceText(text);
            }
        }, labelManager, feedbackManager);

        accessibilityHelper.setLayoutManager(layoutManager);
        accessibilityHelper.setPhoneticEnabled(
                echoController.isMmPhoneticEnabled(), echoController.isShanPhoneticEnabled());
        ViewCompat.setAccessibilityDelegate(keyboardView, accessibilityHelper);

        keyboardView.setOnHoverListener((v, event) -> handleKeyboardHover(event));
        applyNavigationBarInsets(layout);
        return layout;
    }

    private void applyNavigationBarInsets(final View rootView) {
        if (rootView == null) return;

        final int baseLeft = rootView.getPaddingLeft();
        final int baseTop = rootView.getPaddingTop();
        final int baseRight = rootView.getPaddingRight();
        final int baseBottom = rootView.getPaddingBottom();
        final float density = rootView.getResources().getDisplayMetrics().density;
        final int navClearancePx = Math.round(8f * (density > 0f ? density : 1f));

        ViewCompat.setOnApplyWindowInsetsListener(rootView, (v, windowInsets) -> {
            androidx.core.graphics.Insets navInsets = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars());

            int targetBottom = (navInsets.bottom > 0)
                    ? Math.max(baseBottom, navInsets.bottom + navClearancePx)
                    : baseBottom;
            int targetLeft = baseLeft + navInsets.left;
            int targetRight = baseRight + navInsets.right;

            if (v.getPaddingLeft() != targetLeft
                    || v.getPaddingTop() != baseTop
                    || v.getPaddingRight() != targetRight
                    || v.getPaddingBottom() != targetBottom) {
                v.setPadding(targetLeft, baseTop, targetRight, targetBottom);
            }
            return windowInsets;
        });

        if (rootView.isAttachedToWindow()) {
            ViewCompat.requestApplyInsets(rootView);
        } else {
            rootView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(@NonNull View v) {
                    v.removeOnAttachStateChangeListener(this);
                    ViewCompat.requestApplyInsets(v);
                }
                @Override
                public void onViewDetachedFromWindow(@NonNull View v) { }
            });
        }
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        if (echoController != null) {
            echoController.cancelPendingSpeechTasks();
            echoController.resetShadow(true);
        }
        if (!restarting) {
            cancelActiveVoiceInputs();
            hasTextSelection = false;
            if (textProcessor != null) textProcessor.resetPreVowelState();
            if (touchHandler != null) touchHandler.reset();
        }
        super.onStartInput(attribute, restarting);
        if (layoutManager != null) {
            layoutManager.updateEditorInfo(attribute);
            if (!restarting) layoutManager.determineKeyboardForInputType();
        }
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        SharedPreferences prefs = KeyboardUtils.getSafePrefs(this);
        if (prefs.getBoolean("dark_theme", false) != isCurrentDarkTheme) {
            setInputView(onCreateInputView());
        }
        super.onStartInputView(info, restarting);

        if (layoutManager == null || feedbackManager == null || touchHandler == null) return;

        feedbackManager.loadSettings(prefs);
        touchHandler.loadSettings(prefs);
        layoutManager.initKeyboards(prefs);
        autoCapsEnabled = prefs.getBoolean("auto_caps", true);

        if (echoController != null) echoController.loadSettings(prefs);
        if (accessibilityHelper != null && echoController != null) {
            accessibilityHelper.setPhoneticEnabled(
                    echoController.isMmPhoneticEnabled(), echoController.isShanPhoneticEnabled());
        }
        if (labelManager != null) labelManager.setLanguageId(layoutManager.currentLanguageId);

        if (!restarting) {
            layoutManager.isCaps = false;
            layoutManager.isCapsLocked = false;
            layoutManager.isSymbols = false;
            layoutManager.isEmoji = false;
            manualShiftOverride = false;
            if (textProcessor != null) textProcessor.resetPreVowelState();
            if (candidateController != null) candidateController.hideImmediately();
        }
        if (echoController != null) echoController.syncShadowFromIc(getCurrentInputConnection());

        layoutManager.updateEditorInfo(info);
        layoutManager.determineKeyboardForInputType();
        updateShiftState(true);
    }

    private void cancelActiveVoiceInputs() {
        if (echoController != null) echoController.cancelPendingSpeechTasks();
        if (shanVoiceInput != null) shanVoiceInput.cancel();
        if (myanmarOfflineVoiceInput != null) myanmarOfflineVoiceInput.cancelForInputLoss();
        if (systemVoiceInput != null) systemVoiceInput.stopIfActive();
    }

    int prepareShanVoiceCapture() {
        return echoController != null ? echoController.prepareVoiceCapture() : 0;
    }

    void silenceTalkBack() {
        if (echoController != null) echoController.silenceTalkBack();
    }

    void playVoiceHaptic() {
        if (feedbackManager != null) feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_TYPE);
    }

    boolean handleKeyboardHover(MotionEvent event) {
        if (accessibilityHelper != null) accessibilityHelper.handleHoverEvent(event);
        if (touchHandler != null) touchHandler.handleHover(event);
        return true;
    }

    public void stopSpeech() {
        if (echoController != null) echoController.stopSpeech();
    }

    public void announceText(String text) {
        if (echoController != null) echoController.announceText(text);
    }

    SaiNawLabelManager getLabelManager() {
        return labelManager;
    }

    SaiNawEchoController getEchoController() {
        return echoController;
    }

    int getCurrentLanguageId() {
        return layoutManager != null ? layoutManager.currentLanguageId : 0;
    }

    public KeyboardView getKeyboardView() {
        return keyboardView;
    }

    public int getResId(String name) {
        return getResources().getIdentifier(name, "xml", getPackageName());
    }

    boolean isVoicePathPending() {
        return (systemVoiceInput != null && systemVoiceInput.isPending())
                || (shanVoiceInput != null && shanVoiceInput.isCapturePending())
                || (myanmarOfflineVoiceInput != null && myanmarOfflineVoiceInput.isCapturePending());
    }

    private String currentLanguageName() {
        if (layoutManager == null) return "English";
        if (layoutManager.currentLanguageId == 1) return "Myanmar";
        return layoutManager.currentLanguageId == 2 ? "Shan" : "English";
    }

    private static int emojiPageForCode(int code) {
        if (code == -102) return 2;
        if (code == -104) return 3;
        if (code == -105) return 4;
        return 1;
    }

    private void resetModeToAlphabet() {
        layoutManager.isSymbols = false;
        layoutManager.isEmoji = false;
        layoutManager.isCaps = false;
        layoutManager.isCapsLocked = false;
    }

    public void handleInput(int primaryCode, Keyboard.Key key) {
        stopSpeech();
        if (layoutManager == null || feedbackManager == null) return;
        if (primaryCode != -10 && myanmarOfflineVoiceInput != null && myanmarOfflineVoiceInput.isActive()) {
            myanmarOfflineVoiceInput.cancelForInputLoss();
        }
        if (primaryCode != -10) feedbackManager.playSound(primaryCode);

        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;

        if (key != null && key.text != null) {
            ic.commitText(key.text, 1);
            if (textProcessor != null) textProcessor.resetPreVowelState();
            if (echoController != null) {
                echoController.appendIfSynced(key.text);
                echoController.scheduleSmartEchoFromEditBox(key.text.toString());
            }
            if (candidateController != null) candidateController.triggerUpdate(160);
            if (!layoutManager.isSymbols && !layoutManager.isEmoji && layoutManager.isCaps && !layoutManager.isCapsLocked) {
                layoutManager.isCaps = false;
                layoutManager.updateKeyboardLayout();
            }
            manualShiftOverride = false;
            updateShiftState(false);
            return;
        }

        try {
            switch (primaryCode) {
                case -5:
                    handleBackspace(ic);
                    break;

                case -10:
                    manualShiftOverride = false;
                    if (echoController != null) echoController.cancelPendingSpeechTasks();
                    startVoiceInput();
                    break;

                case -1:
                    if (echoController != null) echoController.cancelPendingSpeechTasks();
                    if (layoutManager.isSymbols) {
                        layoutManager.isCaps = !layoutManager.isCaps;
                        if (echoController != null) {
                            echoController.echoDelayed(layoutManager.isCaps ? "More Symbols" : "Symbols");
                        }
                    } else {
                        manualShiftOverride = true;
                        if (layoutManager.isCapsLocked) {
                            layoutManager.isCapsLocked = false;
                            layoutManager.isCaps = false;
                        } else {
                            layoutManager.isCaps = !layoutManager.isCaps;
                        }
                        if (echoController != null) {
                            echoController.echoDelayed(layoutManager.isCaps ? "Shift On" : "Shift Off");
                        }
                    }
                    feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_TYPE);
                    layoutManager.updateKeyboardLayout();
                    break;

                case -2:
                    if (echoController != null) echoController.cancelPendingSpeechTasks();
                    resetModeToAlphabet();
                    layoutManager.isSymbols = true;
                    manualShiftOverride = false;
                    feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_TYPE);
                    layoutManager.updateKeyboardLayout();
                    if (echoController != null) echoController.echoDelayed("Symbols");
                    break;

                case -6:
                    if (echoController != null) echoController.cancelPendingSpeechTasks();
                    resetModeToAlphabet();
                    manualShiftOverride = false;
                    feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_TYPE);
                    layoutManager.updateKeyboardLayout();
                    if (echoController != null) echoController.echoDelayed(currentLanguageName());
                    break;

                case KEYCODE_EMOJI:
                    if (echoController != null) echoController.cancelPendingSpeechTasks();
                    resetModeToAlphabet();
                    layoutManager.isEmoji = true;
                    layoutManager.currentEmojiPage = 1;
                    feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_TYPE);
                    layoutManager.updateKeyboardLayout();
                    if (echoController != null) echoController.echoDelayed("Emoji");
                    break;

                case -102:
                case -103:
                case -104:
                case -105:
                    layoutManager.currentEmojiPage = emojiPageForCode(primaryCode);
                    feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_TYPE);
                    layoutManager.updateKeyboardLayout();
                    break;

                case -101:
                    manualShiftOverride = false;
                    if (echoController != null) echoController.cancelPendingSpeechTasks();
                    if (systemVoiceInput != null) systemVoiceInput.stopIfActive();
                    if (textProcessor != null) textProcessor.resetPreVowelState();
                    feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_TYPE);
                    layoutManager.changeLanguage();
                    if (touchHandler != null) touchHandler.reset();
                    if (labelManager != null) labelManager.setLanguageId(layoutManager.currentLanguageId);
                    if (echoController != null) echoController.echoDelayed(currentLanguageName());
                    break;

                case -4:
                    handleEnter(ic);
                    break;

                case 32:
                    handleSpace(ic);
                    break;

                default:
                    handleCharacterKey(ic, primaryCode, key);
                    break;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        updateShiftState(false);
    }

    private void handleBackspace(InputConnection ic) {
        manualShiftOverride = false;
        if (echoController != null) echoController.cancelPendingSpeechTasks();
        if (textProcessor != null) textProcessor.onCursorOrContextChanged();

        CharSequence selectedText = ic.getSelectedText(0);
        if (selectedText != null && selectedText.length() > 0) {
            ic.commitText("", 1);
            hasTextSelection = false;
            if (echoController != null) {
                echoController.syncShadowFromIc(ic);
                echoController.echoDelayed("Deleted selected text");
            }
        } else {
            boolean smartEchoOn = (echoController != null && echoController.isSmartEchoEnabled());
            CharSequence beforeCustom = smartEchoOn ? ic.getTextBeforeCursor(16, 0) : null;
            if (!textProcessor.handleCustomBackspace(ic)) {
                String deletedStr = "";
                CharSequence beforeDel = ic.getTextBeforeCursor(2, 0);
                if (beforeDel != null && beforeDel.length() > 0) {
                    if (beforeDel.charAt(beforeDel.length() - 1) == KeyboardUtils.ZWSP) {
                        ic.deleteSurroundingText(1, 0);
                        beforeDel = ic.getTextBeforeCursor(2, 0);
                    }
                    if (beforeDel != null && beforeDel.length() > 0) {
                        int len = beforeDel.length();
                        int delCount = (len >= 2
                                && Character.isLowSurrogate(beforeDel.charAt(len - 1))
                                && Character.isHighSurrogate(beforeDel.charAt(len - 2))) ? 2 : 1;
                        deletedStr = beforeDel.subSequence(len - delCount, len).toString();
                        ic.deleteSurroundingText(delCount, 0);
                    }
                }
                if (echoController != null) {
                    echoController.syncShadowFromIc(ic);
                    echoController.echoDeletedChar(deletedStr);
                }
            } else {
                CharSequence afterCustom = smartEchoOn ? ic.getTextBeforeCursor(16, 0) : null;
                if (echoController != null) {
                    echoController.syncShadowFromIc(ic);
                    echoController.echoCustomDeleted(beforeCustom, afterCustom);
                }
            }
        }
        if (candidateController != null) candidateController.triggerUpdate(160);
    }

    private void handleEnter(InputConnection ic) {
        manualShiftOverride = false;
        if (echoController != null) echoController.cancelPendingSpeechTasks();
        if (textProcessor != null) textProcessor.resetPreVowelState();
        feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_TYPE);
        if (echoController != null) echoController.syncIfNeeded(ic);

        EditorInfo editorInfo = getCurrentInputEditorInfo();
        boolean isMultiLine = editorInfo != null
                && (editorInfo.inputType & EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE) != 0;
        if (editorInfo != null && !isMultiLine
                && (editorInfo.imeOptions & EditorInfo.IME_MASK_ACTION) != EditorInfo.IME_ACTION_NONE) {
            sendDefaultEditorAction(true);
        } else {
            ic.commitText("\n", 1);
        }
        if (echoController != null) {
            echoController.echoDelayed(SaiNawLayoutManager.getEnterKeyLabel(editorInfo));
        }
        if (candidateController != null) {
            candidateController.saveWordAndReset(echoController != null ? echoController.getCurrentWordOrNull() : null);
        } else if (echoController != null) {
            echoController.clearCurrentWord();
        }
        if (echoController != null) echoController.resetShadow(true);
        returnFromSymbolsOrEmoji();
    }

    private void handleSpace(InputConnection ic) {
        manualShiftOverride = false;
        if (echoController != null) echoController.cancelPendingSpeechTasks();
        if (textProcessor != null) textProcessor.resetPreVowelState();
        if (echoController != null) echoController.syncIfNeeded(ic);

        String rawWord = echoController != null ? echoController.getCurrentWordOrNull() : null;
        String wordBeforeSpace = rawWord != null ? KeyboardUtils.stripZwsp(rawWord).trim() : null;
        ic.commitText(" ", 1);
        if (echoController != null) {
            echoController.appendToShadow(" ");
            echoController.echoDelayed(wordBeforeSpace != null && !wordBeforeSpace.isEmpty()
                    ? wordBeforeSpace : "Space");
        }
        if (candidateController != null) candidateController.saveWordAndReset(wordBeforeSpace);
        else if (echoController != null) echoController.clearCurrentWord();
        returnFromSymbolsOrEmoji();
    }

    private void handleCharacterKey(InputConnection ic, int primaryCode, Keyboard.Key key) {
        manualShiftOverride = false;
        boolean wasCaps = layoutManager.isCaps;
        boolean customInserted = textProcessor.handleCustomInsert(ic, primaryCode);
        boolean reordered = !customInserted
                && textProcessor.processInput(ic, primaryCode, key, layoutManager.isShanOrMyanmar());

        String committedStr = null;
        if (key != null && key.label != null && key.label.length() > 1) {
            committedStr = key.label.toString();
        } else if (primaryCode >= 32) {
            int cp = primaryCode;
            if (layoutManager.currentLanguageId == 0 && !layoutManager.isSymbols && !layoutManager.isEmoji
                    && wasCaps && Character.isLetter(cp)) {
                cp = Character.toUpperCase(cp);
            }
            committedStr = new String(Character.toChars(cp));
        }

        if (!customInserted && !reordered && committedStr != null) {
            if (echoController != null) echoController.appendIfSynced(committedStr);
        } else if (echoController != null) {
            echoController.markShadowNeedsResync();
        }

        if (echoController != null) echoController.scheduleSmartEchoFromEditBox(committedStr);
        if (!layoutManager.isSymbols && !layoutManager.isEmoji && layoutManager.isCaps && !layoutManager.isCapsLocked) {
            layoutManager.isCaps = false;
            layoutManager.updateKeyboardLayout();
        }
        if (candidateController != null) candidateController.triggerUpdate(160);
    }

    private void returnFromSymbolsOrEmoji() {
        if (layoutManager.isSymbols || layoutManager.isEmoji) {
            layoutManager.isSymbols = false;
            layoutManager.isEmoji = false;
            layoutManager.isCaps = false;
            layoutManager.updateKeyboardLayout();
        }
    }

    void applySuggestion(String suggestion) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (echoController != null) {
            echoController.cancelPendingSpeechTasks();
            echoController.syncShadowFromIc(ic);
            int curLen = echoController.getCurrentWordLength();
            if (curLen > 0) {
                ic.deleteSurroundingText(curLen, 0);
                echoController.deleteTrailingShadow(curLen);
            }
        }
        ic.commitText(suggestion + " ", 1);
        if (textProcessor != null) textProcessor.resetPreVowelState();
        if (echoController != null) {
            echoController.appendToShadow(suggestion + " ");
            echoController.echoDelayed(suggestion);
        }
    }

    void refreshShiftState() {
        updateShiftState(false);
    }

    private void updateShiftState(boolean allowIpc) {
        if (layoutManager == null) return;
        if (layoutManager.currentLanguageId != 0 || layoutManager.isSymbols || layoutManager.isEmoji) return;
        if (layoutManager.isCapsLocked || manualShiftOverride || !autoCapsEnabled) return;

        boolean shouldBeCaps;
        if (!allowIpc && echoController != null && !echoController.isShadowNeedsResync()) {
            shouldBeCaps = echoController.computeCapsFromShadow();
        } else if (allowIpc) {
            InputConnection ic = getCurrentInputConnection();
            EditorInfo ei = getCurrentInputEditorInfo();
            if (ic == null || ei == null || ei.inputType == EditorInfo.TYPE_NULL) return;
            shouldBeCaps = (ic.getCursorCapsMode(ei.inputType) != 0);
        } else {
            return;
        }

        if (layoutManager.isCaps != shouldBeCaps) {
            layoutManager.isCaps = shouldBeCaps;
            layoutManager.updateKeyboardLayout();
        }
    }

    private void startVoiceInput() {
        if (echoController != null) {
            echoController.cancelPendingSpeechTasks();
            echoController.stopSpeech();
            echoController.silenceTalkBack();
        }

        if (layoutManager != null && layoutManager.currentLanguageId == 2) {
            if (canUseShanVoice() && shanVoiceInput != null) shanVoiceInput.toggle();
            return;
        }
        if (layoutManager != null && layoutManager.currentLanguageId == 1 && canUseMyanmarOfflineVoice()) {
            if (myanmarOfflineVoiceInput != null) myanmarOfflineVoiceInput.toggle();
            return;
        }
        if (systemVoiceInput != null) systemVoiceInput.toggle();
    }

    private void onTranscriptCommitted(String committed) {
        if (textProcessor != null) textProcessor.resetPreVowelState();
        if (echoController != null) {
            echoController.appendToShadow(committed);
            echoController.clearCurrentWord();
        }
        if (candidateController != null) candidateController.hideImmediately();
        updateShiftState(false);
    }

    void commitSystemVoiceTranscript(String committed) {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null && committed != null && !committed.isEmpty() && ic.commitText(committed, 1)) {
            onTranscriptCommitted(committed);
        }
    }

    boolean commitShanTranscript(String text) {
        InputConnection ic = getCurrentInputConnection();
        if (!canUseShanVoice() || ic == null || text == null || text.trim().isEmpty()) return false;
        ic.finishComposingText();
        boolean inserted = ic.commitText(text, 1);
        if (inserted) onTranscriptCommitted(text);
        return inserted;
    }

    public void updateHelperState() {
        if (keyboardView instanceof SaiNawKeyboardView && layoutManager != null) {
            Keyboard current = layoutManager.getCurrentKeyboard();
            ((SaiNawKeyboardView) keyboardView).setPlainShanVoice(
                    current == layoutManager.shanKeyboard || current == layoutManager.shanShiftKeyboard);
        }
        if (accessibilityHelper != null && layoutManager != null) {
            accessibilityHelper.setKeyboard(layoutManager.getCurrentKeyboard(),
                    layoutManager.currentLanguageId, layoutManager.isCaps);
        }
        if (shanVoiceInput != null && layoutManager != null) {
            if (voiceLanguageId != layoutManager.currentLanguageId) shanVoiceInput.cancel();
            voiceLanguageId = layoutManager.currentLanguageId;
            shanVoiceInput.setLanguageCode("shn");
            shanVoiceInput.setAvailable(canUseShanVoice());
        }
    }

    private boolean canUseVoiceForLanguage(int langId) {
        return KeyboardUtils.isUserUnlocked(this)
                && layoutManager != null
                && layoutManager.currentLanguageId == langId
                && !layoutManager.isSymbols
                && !layoutManager.isEmoji
                && KeyboardUtils.isPlainTextEditor(getCurrentInputEditorInfo());
    }

    private boolean canUseShanVoice() {
        return canUseVoiceForLanguage(2);
    }

    boolean canUseMyanmarOfflineVoice() {
        return canUseVoiceForLanguage(1)
                && KeyboardUtils.getSafePrefs(this).getBoolean("myanmar_offline_enabled", false);
    }

    int getMyanmarOfflineThreadCount() {
        return Math.max(1, Math.min(4, KeyboardUtils.getSafePrefs(this)
                .getInt("myanmar_offline_threads", MyanmarOfflineRuntime.DEFAULT_THREADS)));
    }

    String getMyanmarOfflineThreadTimings() {
        return KeyboardUtils.getSafePrefs(this)
                .getString("myanmar_offline_thread_timings", "not run");
    }

    void announceMyanmarOfflineStatus(String status) {
        String message = status == null || status.trim().isEmpty() ? "Offline Myanmar status unavailable." : status;
        handler.post(() -> Log.i(MyanmarOfflineRuntime.TAG, "stage=status message=" + message));
    }

    void saveMyanmarOfflineSummary(String summary) {
        String value = summary == null || summary.trim().isEmpty() ? "No model run recorded." : summary;
        KeyboardUtils.getSafePrefs(this).edit().putString("myanmar_offline_last_summary", value).apply();
    }

    interface OfflineCommitCallback {
        void onComplete(boolean inserted, int characterCount);
    }

    void commitMyanmarOfflineTranscript(String text, OfflineCommitCallback callback) {
        handler.post(() -> {
            InputConnection ic = getCurrentInputConnection();
            if (!canUseMyanmarOfflineVoice() || ic == null || text == null || text.trim().isEmpty()) {
                announceMyanmarOfflineStatus("Canceled / Input lost");
                if (callback != null) callback.onComplete(false, 0);
                return;
            }
            String normalized = Normalizer.normalize(text.trim(), Normalizer.Form.NFC);
            String committed = normalized + " ";
            ic.finishComposingText();
            if (!ic.commitText(committed, 1)) {
                announceMyanmarOfflineStatus("Canceled / Input lost");
                if (callback != null) callback.onComplete(false, 0);
                return;
            }
            onTranscriptCommitted(committed);
            int characterCount = normalized.codePointCount(0, normalized.length());
            announceMyanmarOfflineStatus("Done (" + characterCount + " chars)");
            Log.i(MyanmarOfflineRuntime.TAG, "stage=commit_complete chars=" + characterCount);
            if (callback != null) callback.onComplete(true, characterCount);
        });
    }

    private boolean isTouchExplorationActive() {
        return echoController != null && echoController.isTouchExplorationEnabled();
    }

    @Override
    public void onKey(int p, int[] k) {
        if (isTouchExplorationActive() && touchHandler != null && touchHandler.consumeHoverOwnedTouch()) return;
        if (touchHandler != null && touchHandler.isLongPressHandled()) return;
        handleInput(p, null);
    }

    @Override
    public void onText(CharSequence t) {
        if (isTouchExplorationActive() && touchHandler != null && touchHandler.consumeHoverOwnedTouch()) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || t == null) return;
        stopSpeech();
        ic.commitText(t, 1);
        if (textProcessor != null) textProcessor.resetPreVowelState();
        if (echoController != null) {
            echoController.appendIfSynced(t);
            echoController.scheduleSmartEchoFromEditBox(t.toString());
        }
        if (candidateController != null) candidateController.triggerUpdate(160);
        if (feedbackManager != null) feedbackManager.playSound(0);
        if (layoutManager != null && !layoutManager.isSymbols && !layoutManager.isEmoji
                && layoutManager.isCaps && !layoutManager.isCapsLocked) {
            layoutManager.isCaps = false;
            layoutManager.updateKeyboardLayout();
        }
        manualShiftOverride = false;
        updateShiftState(false);
    }

    @Override
    public void onPress(int p) {
        if (feedbackManager != null) feedbackManager.playHaptic(SaiNawFeedbackManager.HAPTIC_FOCUS);
        if (touchHandler != null) touchHandler.handleStandardPress(p);
    }

    @Override
    public void onRelease(int p) {
        if (touchHandler != null) touchHandler.cancelAllLongPress();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isInputViewShown()) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                String text = moveCursorNativelyAndGetText(false, AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER);
                announceText(text != null ? text : "Start");
                return true;
            } else if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                String text = moveCursorNativelyAndGetText(true, AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER);
                announceText(text != null ? text : "End");
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (isInputViewShown() && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public void swipeLeft() {
        String text = moveCursorNativelyAndGetText(false, AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER);
        announceText(text != null ? text : "Start");
    }

    @Override
    public void swipeRight() {
        String text = moveCursorNativelyAndGetText(true, AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_CHARACTER);
        announceText(text != null ? text : "End");
    }

    public String moveCursorNativelyAndGetText(boolean isForward, int granularity) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return null;

        ExtractedText extractedText = ic.getExtractedText(new ExtractedTextRequest(), 0);
        if (extractedText == null || extractedText.text == null) return null;

        int currentPos = extractedText.selectionStart;
        String text = extractedText.text.toString();
        int newPos = currentPos;
        String traversedText = null;

        if (granularity == AccessibilityNodeInfoCompat.MOVEMENT_GRANULARITY_WORD) {
            if (isForward) {
                newPos = text.indexOf(' ', currentPos);
                newPos = (newPos == -1) ? text.length() : newPos + 1;
                if (newPos > currentPos) traversedText = text.substring(currentPos, newPos);
            } else if (currentPos > 0) {
                newPos = text.lastIndexOf(' ', currentPos - 2);
                newPos = (newPos == -1) ? 0 : newPos + 1;
                if (currentPos > newPos) traversedText = text.substring(newPos, currentPos);
            }
        } else {
            if (isForward && currentPos < text.length()) {
                newPos = currentPos + 1;
                traversedText = text.substring(currentPos, newPos);
            } else if (!isForward && currentPos > 0) {
                newPos = currentPos - 1;
                traversedText = text.substring(newPos, currentPos);
            }
        }

        if (newPos != currentPos) {
            ic.setSelection(newPos, newPos);
            if (echoController != null) echoController.markShadowNeedsResync();
            if (textProcessor != null) textProcessor.onCursorOrContextChanged();
            return traversedText;
        }
        return null;
    }

    @Override public void swipeDown() { }
    @Override public void swipeUp() { }

    @Override
    public void onWindowHidden() {
        cancelActiveVoiceInputs();
        super.onWindowHidden();
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        cancelActiveVoiceInputs();
        super.onFinishInputView(finishingInput);
    }

    @Override
    public void onFinishInput() {
        cancelActiveVoiceInputs();
        super.onFinishInput();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            MyanmarOfflineRuntime.getInstance(this).onTrimMemoryBackground();
        }
    }

    @Override
    public void onDestroy() {
        if (echoController != null) {
            echoController.release();
            echoController = null;
        }
        if (systemVoiceInput != null) {
            systemVoiceInput.destroy();
            systemVoiceInput = null;
        }
        if (accessibilityHelper != null) accessibilityHelper.shutdown();
        if (feedbackManager != null) feedbackManager.release();
        if (shanVoiceInput != null) shanVoiceInput.destroy();
        if (myanmarOfflineVoiceInput != null) myanmarOfflineVoiceInput.destroy();
        if (voiceBells != null) {
            voiceBells.release();
            voiceBells = null;
        }
        super.onDestroy();
        if (candidateController != null) {
            candidateController.destroy();
            candidateController = null;
        }
        if (touchHandler != null) touchHandler.cancelAllLongPress();
    }

    @Override
    public void onUpdateSelection(int oldSelStart, int oldSelEnd, int newSelStart, int newSelEnd,
                                  int candidatesStart, int candidatesEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd);
        hasTextSelection = (newSelStart != newSelEnd);
        if (newSelStart == 0 && newSelEnd == 0) {
            if (echoController != null) echoController.resetShadow(true);
            if (textProcessor != null) textProcessor.onCursorOrContextChanged();
            updateShiftState(true);
        } else if (newSelEnd != oldSelEnd + 1 || hasTextSelection) {
            if (echoController != null) echoController.markShadowNeedsResync();
            if (Math.abs(newSelEnd - oldSelEnd) > 2) {
                if (textProcessor != null) textProcessor.onCursorOrContextChanged();
                updateShiftState(true);
            }
        }
    }
}
