package com.sainaw.mm.board;

import android.content.Context;
import android.inputmethodservice.Keyboard;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;

final class SaiNawLabelManager {
    private interface LineConsumer {
        void accept(String key, String value);
    }

    private final HashMap<Integer, String> emojiMap = new HashMap<>();
    private final HashMap<Integer, String> phoneticMap = new HashMap<>();
    private int currentLanguageId = 0;

    SaiNawLabelManager(Context context) {
        loadAssetMap(context, "emoji_mapping.txt", (key, value) -> {
            if (!key.isEmpty()) {
                emojiMap.put(key.codePointAt(0), value);
            }
        });
        loadAssetMap(context, "pronunciation_mapping.txt", (key, value) -> {
            try {
                phoneticMap.put(Integer.parseInt(key), value);
            } catch (NumberFormatException ignored) { }
        });
    }

    private static void loadAssetMap(Context context, String assetName, LineConsumer consumer) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(context.getAssets().open(assetName), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || !line.contains("=")) continue;
                String[] parts = line.split("=", 2);
                if (parts.length == 2) {
                    consumer.accept(parts[0].trim(), parts[1].trim());
                }
            }
        } catch (Exception ignored) { }
    }

    void setLanguageId(int languageId) {
        this.currentLanguageId = languageId;
    }

    String getPronunciation(int code) {
        if (currentLanguageId == 1) {
            String mapped = phoneticMap.get(code);
            if (mapped != null) return mapped;
        }
        return String.valueOf((char) code);
    }

    String getEmojiDescription(int code) {
        return emojiMap.get(code);
    }

    boolean hasEmojiDescription(int code) {
        return emojiMap.containsKey(code);
    }

    int resolveEmojiCode(Keyboard.Key key) {
        if (key == null || key.codes == null || key.codes.length == 0) return 0;
        int code = key.codes[0];
        if (hasEmojiDescription(code)) return code;
        if (key.label != null && key.label.length() > 0) {
            int labelCode = Character.codePointAt(key.label, 0);
            if (hasEmojiDescription(labelCode)) return labelCode;
        }
        return 0;
    }
}
