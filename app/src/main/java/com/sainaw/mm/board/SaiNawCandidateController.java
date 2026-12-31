package com.sainaw.mm.board;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.os.Build;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class SaiNawCandidateController {
    private final SaiNawKeyboardService service;
    private final Handler handler;
    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor();
    private final List<TextView> candidateViews = new ArrayList<>();

    private LinearLayout candidateContainer;
    private SuggestionDB suggestionDB;
    private boolean isReceiverRegistered = false;
    private boolean preloadQueued = false;
    private boolean destroyed = false;
    private int viewGeneration = 0;

    private final Runnable pendingCandidateUpdate = this::performCandidateSearch;

    private final View.OnClickListener candidateListener = v -> {
        String suggestion = (String) v.getTag();
        if (suggestion != null) pickSuggestion(suggestion);
    };

    private final BroadcastReceiver userUnlockReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_USER_UNLOCKED.equals(intent.getAction())
                    && !destroyed && !preloadQueued && !dbExecutor.isShutdown()) {
                preloadQueued = true;
                dbExecutor.execute(SaiNawCandidateController.this::getSuggestionDb);
            }
        }
    };

    SaiNawCandidateController(SaiNawKeyboardService service, Handler handler) {
        this.service = service;
        this.handler = handler;
    }

    private SuggestionDB getSuggestionDb() {
        SuggestionDB db = suggestionDB;
        if (db == null) {
            db = SuggestionDB.getInstance(service);
            suggestionDB = db;
        }
        return db;
    }

    void bindView(LinearLayout container, boolean isDarkTheme) {
        handler.removeCallbacks(pendingCandidateUpdate);
        viewGeneration++;
        this.candidateContainer = container;
        initCandidateViews(isDarkTheme);
        ensureDbOrUnlockReceiver();
    }

    private void ensureDbOrUnlockReceiver() {
        if (destroyed) return;
        if (KeyboardUtils.isUserUnlocked(service)) {
            if (!preloadQueued && !dbExecutor.isShutdown()) {
                preloadQueued = true;
                dbExecutor.execute(this::getSuggestionDb);
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !isReceiverRegistered) {
            service.registerReceiver(userUnlockReceiver, new IntentFilter(Intent.ACTION_USER_UNLOCKED));
            isReceiverRegistered = true;
        }
    }

    private void initCandidateViews(boolean isDarkTheme) {
        candidateViews.clear();
        if (candidateContainer == null) return;
        candidateContainer.removeAllViews();
        candidateContainer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int textColor = isDarkTheme ? Color.WHITE : Color.BLACK;
        for (int i = 0; i < 3; i++) {
            TextView tv = new TextView(service);
            tv.setTextColor(textColor);
            tv.setTextSize(18);
            tv.setPadding(30, 10, 30, 10);
            tv.setGravity(Gravity.CENTER);
            tv.setBackgroundResource(android.R.drawable.btn_default);
            setCandidateViewState(tv, null, false);
            tv.setOnClickListener(candidateListener);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
            p.setMargins(5, 0, 5, 0);
            candidateContainer.addView(tv, p);
            candidateViews.add(tv);
        }
    }

    private static void setCandidateViewState(TextView tv, String word, boolean visible) {
        if (visible && word != null) {
            if (!word.equals(tv.getTag())) {
                tv.setText(word);
                tv.setTag(word);
            }
            if (tv.getVisibility() != View.VISIBLE) tv.setVisibility(View.VISIBLE);
            tv.setClickable(true);
            tv.setFocusable(true);
            tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        } else {
            if (tv.getVisibility() != View.INVISIBLE) tv.setVisibility(View.INVISIBLE);
            if (tv.getTag() != null) {
                tv.setText("");
                tv.setTag(null);
            }
            tv.setClickable(false);
            tv.setFocusable(false);
            tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
    }

    void hideImmediately() {
        handler.removeCallbacks(pendingCandidateUpdate);
        for (TextView tv : candidateViews) {
            setCandidateViewState(tv, null, false);
        }
    }

    void triggerUpdate(long delayMillis) {
        if (destroyed) return;
        handler.removeCallbacks(pendingCandidateUpdate);
        SaiNawEchoController echo = service.getEchoController();
        if (echo != null && !echo.isShadowNeedsResync() && echo.getCurrentWordLength() == 0) {
            hideImmediately();
            return;
        }
        handler.postDelayed(pendingCandidateUpdate, delayMillis);
    }

    void saveWordAndReset(String wordToSave) {
        if (!destroyed && wordToSave != null && !wordToSave.isEmpty()
                && KeyboardUtils.isUserUnlocked(service) && !dbExecutor.isShutdown()) {
            dbExecutor.execute(() -> getSuggestionDb().saveWord(wordToSave));
        }
        SaiNawEchoController echo = service.getEchoController();
        if (echo != null) echo.clearCurrentWord();
        hideImmediately();
    }

    private void performCandidateSearch() {
        if (destroyed) return;
        SaiNawEchoController echo = service.getEchoController();
        if (echo == null) {
            hideImmediately();
            return;
        }
        if (echo.isShadowNeedsResync()) {
            echo.syncShadowFromIc(service.getCurrentInputConnection());
        }
        final String queryWord = echo.getCurrentWord();
        if (queryWord.isEmpty() || !KeyboardUtils.isUserUnlocked(service) || dbExecutor.isShutdown()) {
            hideImmediately();
            return;
        }
        final int gen = viewGeneration;
        dbExecutor.execute(() -> {
            final List<String> suggestions = getSuggestionDb().getSuggestions(queryWord);
            handler.post(() -> {
                if (destroyed || gen != viewGeneration) return;
                SaiNawEchoController currentEcho = service.getEchoController();
                if (currentEcho == null || !currentEcho.getCurrentWord().equals(queryWord)) return;
                for (int i = 0; i < candidateViews.size(); i++) {
                    TextView tv = candidateViews.get(i);
                    if (i < suggestions.size()) setCandidateViewState(tv, suggestions.get(i), true);
                    else setCandidateViewState(tv, null, false);
                }
            });
        });
    }

    private void pickSuggestion(String suggestion) {
        if (destroyed) return;
        service.applySuggestion(suggestion);
        saveWordAndReset(suggestion);
        service.refreshShiftState();
    }

    void destroy() {
        if (destroyed) return;
        destroyed = true;
        handler.removeCallbacks(pendingCandidateUpdate);
        if (!dbExecutor.isShutdown()) dbExecutor.shutdown();
        if (isReceiverRegistered) {
            try { service.unregisterReceiver(userUnlockReceiver); } catch (Exception ignored) { }
            isReceiverRegistered = false;
        }
    }
}
