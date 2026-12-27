package com.sainaw.mm.board;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class MyanmarOfflineRuntimeTest {
    @Test
    public void removesSpacesBetweenMyanmarCharacters() {
        assertEquals("ဘာလုပ်နေလဲ", MyanmarOfflineRuntime.normalizeDecodedText("ဘာ လုပ် နေ လဲ"));
    }

    @Test
    public void removesSpacesAcrossSingleCharacterRuns() {
        assertEquals("ကခဂ", MyanmarOfflineRuntime.normalizeDecodedText("က ခ ဂ"));
    }

    @Test
    public void removesSpacesBeforeMyanmarPunctuation() {
        assertEquals("နေကောင်းလား။", MyanmarOfflineRuntime.normalizeDecodedText("နေ ကောင်း လား ။"));
    }

    @Test
    public void preservesSpacesBetweenEnglishWords() {
        assertEquals("hello world", MyanmarOfflineRuntime.normalizeDecodedText("hello world"));
    }

    @Test
    public void preservesMyanmarLatinAndDigitBoundaries() {
        assertEquals("ကျွန်တော် Redmi 14C သုံးတယ်",
                MyanmarOfflineRuntime.normalizeDecodedText("ကျွန်တော် Redmi 14C သုံးတယ်"));
    }

    @Test
    public void normalizesMyanmarTextToNfc() {
        assertEquals("\u1026", MyanmarOfflineRuntime.normalizeDecodedText("\u1025\u102e"));
    }
}
