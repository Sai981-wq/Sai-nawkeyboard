package com.sainaw.mm.board;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.UserManager;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import androidx.core.content.ContextCompat;

final class KeyboardUtils {
    static final String PREFS_NAME = "KeyboardPrefs";
    static final char ZWSP = '\u200B';

    private KeyboardUtils() { }

    static boolean isUserUnlocked(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            UserManager um = (UserManager) context.getSystemService(Context.USER_SERVICE);
            return um != null && um.isUserUnlocked();
        }
        return true;
    }

    static Context getSafeContext(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !isUserUnlocked(context)) {
            return context.createDeviceProtectedStorageContext();
        }
        return context;
    }

    static SharedPreferences getSafePrefs(Context context) {
        return getSafeContext(context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    static String stripZwsp(String text) {
        if (text == null || text.isEmpty()) return "";
        return text.replace(String.valueOf(ZWSP), "");
    }

    static boolean containsMyanmarOrShanScript(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= '\u1000' && c <= '\u109F')
                    || (c >= '\uAA60' && c <= '\uAA7F')
                    || (c >= '\uA9E0' && c <= '\uA9FF')) {
                return true;
            }
        }
        return false;
    }

    static boolean isPlainTextEditor(EditorInfo info) {
        if (info == null) return false;
        int kind = info.inputType & InputType.TYPE_MASK_CLASS;
        if (kind != InputType.TYPE_CLASS_TEXT) return false;
        int variation = info.inputType & InputType.TYPE_MASK_VARIATION;
        return variation != InputType.TYPE_TEXT_VARIATION_PASSWORD
                && variation != InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                && variation != InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
    }

    static boolean ensureRecordAudioPermission(Context context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        Intent intent = new Intent(context, ShanVoiceConsentActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
        return false;
    }

    static String safeMessage(Throwable error) {
        String message = error == null ? null : error.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return error == null ? "Unknown error" : error.getClass().getSimpleName();
        }
        return message.replace('\n', ' ').replace('\r', ' ').trim();
    }
}
