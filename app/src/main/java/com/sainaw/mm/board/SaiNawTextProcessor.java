package com.sainaw.mm.board;

import android.inputmethodservice.Keyboard;
import android.view.inputmethod.InputConnection;

public class SaiNawTextProcessor {
    private static final int MM_THWAY_HTOE = 4145;
    private static final int SHAN_E = 4228;
    private static final int MM_I = 4141;
    private static final int MM_U = 4143;
    private static final int MM_UU = 4144;
    private static final int MM_ANUSVARA = 4150;

    private boolean mayHavePreVowel = false;

    public static boolean isConsonant(int c) {
        return (c >= '\u1000' && c <= '\u102A')
                || (c == '\u103F')
                || (c >= '\u1040' && c <= '\u1049')
                || (c == '\u104E')
                || (c >= '\u1050' && c <= '\u1055')
                || (c >= '\u1075' && c <= '\u1081')
                || (c >= '\uA9E0' && c <= '\uA9E6')
                || (c >= '\uAA60' && c <= '\uAA6F');
    }

    public static boolean isMedial(int code) {
        return (code >= '\u103B' && code <= '\u103E') || (code == '\u1082');
    }

    public static String normalizeText(String input) {
        if (input == null || input.isEmpty()) return input;

        char[] chars = KeyboardUtils.stripZwsp(input).toCharArray();
        int len = chars.length;

        for (int i = 1; i < len; i++) {
            char current = chars[i];
            char prev = chars[i - 1];

            if (prev == '\u1031' || prev == '\u1084') {
                if (isMedial(current)) {
                    chars[i - 1] = current;
                    chars[i] = prev;
                } else if (isConsonant(current)) {
                    boolean shouldSwap = true;
                    if (i + 1 < len) {
                        char nextChar = chars[i + 1];
                        if (nextChar == '\u103A' || nextChar == '\u1039') {
                            shouldSwap = false;
                        }
                    }
                    if (shouldSwap && i >= 2) {
                        char prevPrev = chars[i - 2];
                        if (isConsonant(prevPrev) || isMedial(prevPrev)) {
                            shouldSwap = false;
                        }
                    }
                    if (shouldSwap) {
                        chars[i - 1] = current;
                        chars[i] = prev;
                    }
                }
                continue;
            }

            if ((current == '\u102D' && (prev == '\u102F' || prev == '\u1030'))
                    || (current == '\u102F' && (prev == '\u1036' || prev == '\u1037'))
                    || (current == '\u103D' && prev == '\u103E')) {
                chars[i - 1] = current;
                chars[i] = prev;
            }
        }
        return new String(chars);
    }

    public void onCursorOrContextChanged() {
        mayHavePreVowel = true;
    }

    public void resetPreVowelState() {
        mayHavePreVowel = false;
    }

    public boolean handleCustomInsert(InputConnection ic, int primaryCode) {
        if (ic == null) return false;

        if (isConsonant(primaryCode) || isMedial(primaryCode)) {
            CharSequence beforeCursor = ic.getTextBeforeCursor(2, 0);
            if (beforeCursor != null && beforeCursor.length() >= 2) {
                int len = beforeCursor.length();
                if (beforeCursor.charAt(len - 2) == '\u1031' && beforeCursor.charAt(len - 1) == KeyboardUtils.ZWSP) {
                    ic.beginBatchEdit();
                    ic.deleteSurroundingText(2, 0);
                    ic.commitText(String.valueOf((char) primaryCode) + "\u1031", 1);
                    ic.endBatchEdit();
                    return true;
                }
            }
        }
        return false;
    }

    public boolean handleCustomBackspace(InputConnection ic) {
        if (ic == null) return false;

        CharSequence beforeCursor = ic.getTextBeforeCursor(4, 0);
        if (beforeCursor == null || beforeCursor.length() == 0) return false;

        String text = beforeCursor.toString();
        int deleteCount = 0;
        boolean hasTrailingZwsp = false;
        if (text.charAt(text.length() - 1) == KeyboardUtils.ZWSP) {
            hasTrailingZwsp = true;
            text = text.substring(0, text.length() - 1);
            deleteCount = 1;
        }

        int len = text.length();
        if (len >= 2 && text.charAt(len - 1) == '\u1031') {
            char prevChar = text.charAt(len - 2);
            if (isConsonant(prevChar)) {
                ic.beginBatchEdit();
                ic.deleteSurroundingText(deleteCount + 2, 0);
                ic.commitText("\u1031" + KeyboardUtils.ZWSP, 1);
                ic.endBatchEdit();
                return true;
            } else if (isMedial(prevChar)) {
                ic.beginBatchEdit();
                ic.deleteSurroundingText(deleteCount + 2, 0);
                ic.commitText("\u1031", 1);
                ic.endBatchEdit();
                return true;
            }
        }

        if (hasTrailingZwsp && len >= 1 && text.charAt(len - 1) == '\u1031') {
            ic.beginBatchEdit();
            ic.deleteSurroundingText(deleteCount + 1, 0);
            ic.endBatchEdit();
            return true;
        }
        return false;
    }

    public boolean processInput(InputConnection ic, int primaryCode, Keyboard.Key key, boolean isShanOrMyanmar) {
        if (ic == null) return false;

        String charStr = (key != null && key.label != null && key.label.length() > 1)
                ? key.label.toString() : String.valueOf((char) primaryCode);

        if ((primaryCode >= 48 && primaryCode <= 57) || !isShanOrMyanmar) {
            mayHavePreVowel = false;
            ic.commitText(charStr, 1);
            return false;
        }

        if (primaryCode == MM_THWAY_HTOE || primaryCode == SHAN_E) {
            ic.commitText(String.valueOf(KeyboardUtils.ZWSP) + charStr, 1);
            mayHavePreVowel = true;
            return true;
        }

        boolean needMedialCheck = isMedial(primaryCode);
        boolean needVowelStackCheck = (primaryCode == MM_I || primaryCode == MM_U);
        if (!mayHavePreVowel && !needMedialCheck && !needVowelStackCheck) {
            ic.commitText(charStr, 1);
            return false;
        }

        CharSequence lastTwo = ic.getTextBeforeCursor(2, 0);
        int len = (lastTwo != null) ? lastTwo.length() : 0;

        if (mayHavePreVowel) {
            mayHavePreVowel = false;
            if (len == 2 && lastTwo.charAt(0) == KeyboardUtils.ZWSP
                    && (lastTwo.charAt(1) == MM_THWAY_HTOE || lastTwo.charAt(1) == SHAN_E)) {
                ic.beginBatchEdit();
                ic.deleteSurroundingText(2, 0);
                ic.commitText(charStr + lastTwo.charAt(1), 1);
                ic.endBatchEdit();
                return true;
            }
        }

        if (needMedialCheck && len >= 1) {
            char prev = lastTwo.charAt(len - 1);
            if (prev == MM_THWAY_HTOE || prev == SHAN_E) {
                ic.beginBatchEdit();
                ic.deleteSurroundingText(1, 0);
                ic.commitText(charStr + prev, 1);
                ic.endBatchEdit();
                return true;
            }
        }

        if (needVowelStackCheck && len >= 1) {
            char prev = lastTwo.charAt(len - 1);
            if ((primaryCode == MM_I && (prev == MM_U || prev == MM_UU))
                    || (primaryCode == MM_U && prev == MM_ANUSVARA)) {
                ic.beginBatchEdit();
                ic.deleteSurroundingText(1, 0);
                ic.commitText(charStr + prev, 1);
                ic.endBatchEdit();
                return true;
            }
        }

        ic.commitText(charStr, 1);
        return false;
    }
}

