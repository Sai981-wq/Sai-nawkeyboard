package com.sainaw.mm.board;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

public final class ShanOfflineEngine {
    private static final String TAG = "ShanOfflineEngine";
    private static final String ASR_ASSET = "tinyasr/shn.tzf";
    private static final String ASR_ASSET_GZ = "tinyasr/shn.tzf.gz";
    private static final String VAD_ASSET = "tinyasr/silero_vad.onnx";
    private static final String VAD_ASSET_GZ = "tinyasr/silero_vad.onnx.gz";
    private static final String ASR_FILE = "shn.tzf";
    private static final String VAD_FILE = "silero_vad.onnx";
    private static final String MARKER_FILE = "models_version.txt";
    private static final String PREFERRED_LANG = "th";

    private static final boolean NATIVE_LOADED;
    private static final String NATIVE_ERROR;

    static {
        boolean ok = false;
        String err = null;
        try {
            System.loadLibrary("tinyasr_jni");
            ok = true;
        } catch (Throwable t) {
            err = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.e(TAG, "Failed to load native library tinyasr_jni", t);
        }
        NATIVE_LOADED = ok;
        NATIVE_ERROR = err;
    }

    public static final class Result {
        public final boolean ok;
        public final String text;
        public final String rawThai;
        public final String error;
        public final long elapsedMs;
        public final int segments;

        private Result(boolean ok, String text, String rawThai, String error, long elapsedMs, int segments) {
            this.ok = ok;
            this.text = text;
            this.rawThai = rawThai;
            this.error = error;
            this.elapsedMs = elapsedMs;
            this.segments = segments;
        }

        static Result success(String text, String rawThai, long elapsedMs, int segments) {
            return new Result(true, text, rawThai, null, elapsedMs, segments);
        }

        static Result failure(String error, long elapsedMs) {
            return new Result(false, "", "", error, elapsedMs, 0);
        }
    }

    private final Context appContext;
    private final ExecutorService executor;
    private volatile boolean closed = false;
    private long nativeHandle = 0L;
    private String activeLang = null;

    public ShanOfflineEngine(Context context) {
        this.appContext = context.getApplicationContext();
        this.executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable r) {
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND);
                        } catch (RuntimeException ignored) { }
                        r.run();
                    }
                }, "shan-tinyasr");
                t.setDaemon(true);
                return t;
            }
        });
    }

    public static boolean isNativeAvailable() {
        return NATIVE_LOADED;
    }

    public static String getNativeLoadError() {
        return NATIVE_ERROR;
    }

    public void warmUpAsync() {
        if (closed || !NATIVE_LOADED) {
            return;
        }
        executor.execute(new Runnable() {
            @Override
            public void run() {
                String err = ensureLoadedOnWorker();
                if (err != null) {
                    Log.w(TAG, "Warm-up failed: " + err);
                }
            }
        });
    }

    public Result transcribePcm16Le(byte[] pcmBytes, int byteLength, int beam) {
        long start = System.currentTimeMillis();
        if (pcmBytes == null || byteLength < 2) {
            return Result.success("", "", 0, 0);
        }
        int safeLen = Math.min(byteLength, pcmBytes.length);
        int samples = safeLen / 2;
        float[] pcm = new float[samples];
        for (int i = 0; i < samples; i++) {
            int lo = pcmBytes[i * 2] & 0xFF;
            int hi = pcmBytes[i * 2 + 1];
            short s = (short) ((hi << 8) | lo);
            pcm[i] = s / 32768.0f;
        }
        return transcribeFloatPcm(pcm, samples, beam, start);
    }

    public Result transcribePcm16(short[] pcm16, int sampleCount, int beam) {
        long start = System.currentTimeMillis();
        if (pcm16 == null || sampleCount <= 0) {
            return Result.success("", "", 0, 0);
        }
        int samples = Math.min(sampleCount, pcm16.length);
        float[] pcm = new float[samples];
        for (int i = 0; i < samples; i++) {
            pcm[i] = pcm16[i] / 32768.0f;
        }
        return transcribeFloatPcm(pcm, samples, beam, start);
    }

    private Result transcribeFloatPcm(final float[] pcm, final int samples, final int beam, final long startMs) {
        if (closed) {
            return Result.failure("Engine is closed", System.currentTimeMillis() - startMs);
        }
        if (!NATIVE_LOADED) {
            return Result.failure("Native library unavailable: " + NATIVE_ERROR, System.currentTimeMillis() - startMs);
        }
        try {
            Future<Result> future = executor.submit(new Callable<Result>() {
                @Override
                public Result call() {
                    String loadErr = ensureLoadedOnWorker();
                    if (loadErr != null) {
                        return Result.failure(loadErr, System.currentTimeMillis() - startMs);
                    }
                    String[] errOut = new String[1];
                    byte[] rawBytes = nativeTranscribe(nativeHandle, activeLang, beam, pcm, samples, errOut);
                    if (rawBytes == null) {
                        return Result.failure(
                                errOut[0] != null ? errOut[0] : "Transcription failed",
                                System.currentTimeMillis() - startMs);
                    }
                    if (rawBytes.length == 0) {
                        return Result.success("", "", System.currentTimeMillis() - startMs, 0);
                    }
                    try {
                        String rawLines = new String(rawBytes, StandardCharsets.UTF_8);
                        StringBuilder thaiBuilder = new StringBuilder();
                        int segments = 0;
                        for (String line : rawLines.split("\n")) {
                            String trimmed = line.trim();
                            if (trimmed.isEmpty()) {
                                continue;
                            }
                            JSONArray arr = new JSONArray(trimmed);
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject obj = arr.optJSONObject(i);
                                if (obj == null) {
                                    continue;
                                }
                                String piece = obj.optString("text", "");
                                if (!piece.isEmpty()) {
                                    appendPiece(thaiBuilder, piece);
                                    segments++;
                                }
                            }
                        }
                        String rawThai = thaiBuilder.toString().trim();
                        String shan = ShanThaiConverter.thaiToShan(rawThai).trim();
                        return Result.success(shan, rawThai, System.currentTimeMillis() - startMs, segments);
                    } catch (Throwable t) {
                        return Result.failure("JSON parse error: " + t.getMessage(),
                                System.currentTimeMillis() - startMs);
                    }
                }
            });
            return future.get(90, TimeUnit.SECONDS);
        } catch (Throwable t) {
            return Result.failure(t.getClass().getSimpleName() + ": " + t.getMessage(),
                    System.currentTimeMillis() - startMs);
        }
    }

    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        executor.execute(new Runnable() {
            @Override
            public void run() {
                if (nativeHandle != 0L) {
                    nativeFree(nativeHandle);
                    nativeHandle = 0L;
                }
            }
        });
        executor.shutdown();
    }

    private String ensureLoadedOnWorker() {
        if (nativeHandle != 0L && activeLang != null) {
            return null;
        }
        File dir = new File(appContext.getFilesDir(), "tinyasr");
        File asrFile = new File(dir, ASR_FILE);
        File vadFile = new File(dir, VAD_FILE);
        try {
            ensureModelsExtracted(dir, asrFile, vadFile);
        } catch (IOException e) {
            return "Model unpack failed: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        String[] errOut = new String[1];
        long h = nativeLoad(asrFile.getAbsolutePath(), vadFile.getAbsolutePath(), errOut);
        if (h == 0L) {
            return errOut[0] != null ? errOut[0] : "tinyasr_load_file failed";
        }
        String[] langs = nativeGetLanguages(h);
        String chosen = pickLanguage(langs);
        if (chosen == null) {
            nativeFree(h);
            return "Model does not contain expected language '" + PREFERRED_LANG + "'";
        }
        nativeHandle = h;
        activeLang = chosen;
        Log.i(TAG, "TinyASR ready (v" + nativeVersion() + ", lang=" + chosen + ")");
        return null;
    }

    private static String pickLanguage(String[] langs) {
        if (langs == null || langs.length == 0) {
            return null;
        }
        for (String code : langs) {
            if (code != null && code.equalsIgnoreCase(PREFERRED_LANG)) {
                return code;
            }
        }
        if (langs.length == 1 && langs[0] != null && !langs[0].isEmpty()) {
            Log.w(TAG, "Language 'th' not found; using sole model language: " + langs[0]);
            return langs[0];
        }
        return null;
    }

    private void ensureModelsExtracted(File dir, File asrFile, File vadFile) throws IOException {
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Cannot create directory: " + dir.getAbsolutePath());
        }
        String expectedMarker = "v2:" + getAppVersionCode();
        File marker = new File(dir, MARKER_FILE);
        if (marker.exists() && asrFile.length() > 1_000_000L && vadFile.length() > 100_000L) {
            String current = readSmallFile(marker);
            if (expectedMarker.equals(current)) {
                return;
            }
        }
        AssetManager am = appContext.getAssets();
        copyOrGunzipAsset(am, ASR_ASSET, ASR_ASSET_GZ, asrFile);
        copyOrGunzipAsset(am, VAD_ASSET, VAD_ASSET_GZ, vadFile);
        writeSmallFile(marker, expectedMarker);
    }

    private long getAppVersionCode() {
        try {
            PackageInfo pi = appContext.getPackageManager()
                    .getPackageInfo(appContext.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= 28) {
                return pi.getLongVersionCode();
            }
            return pi.versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            return 0L;
        }
    }

    private static InputStream openAssetStream(AssetManager am, String plainAsset, String gzAsset)
            throws IOException {
        try {
            return am.open(plainAsset);
        } catch (IOException plainErr) {
            try {
                return am.open(gzAsset);
            } catch (IOException gzErr) {
                throw new IOException(plainAsset + " (" + plainErr.getClass().getSimpleName()
                        + ") / " + gzAsset + " (" + gzErr.getClass().getSimpleName() + ")", gzErr);
            }
        }
    }

    private static void copyOrGunzipAsset(AssetManager am, String plainAsset, String gzAsset, File outFile)
            throws IOException {
        File tmp = new File(outFile.getParentFile(), outFile.getName() + ".tmp");
        try (InputStream opened = openAssetStream(am, plainAsset, gzAsset);
             BufferedInputStream bis = new BufferedInputStream(opened, 32768)) {
            bis.mark(4);
            int b0 = bis.read();
            int b1 = bis.read();
            bis.reset();
            boolean isGzip = (b0 == 0x1F && b1 == 0x8B);
            try (InputStream src = isGzip ? new GZIPInputStream(bis, 32768) : bis;
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 32768)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = src.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
        if (outFile.exists() && !outFile.delete()) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Cannot replace " + outFile.getName());
        }
        if (!tmp.renameTo(outFile)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Cannot rename temp file to " + outFile.getName());
        }
    }

    private static String readSmallFile(File f) {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line = br.readLine();
            return line != null ? line.trim() : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static void writeSmallFile(File f, String text) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
    }

    private static void appendPiece(StringBuilder sb, String piece) {
        if (piece == null || piece.isEmpty()) {
            return;
        }
        if (sb.length() == 0) {
            sb.append(piece);
            return;
        }
        char last = sb.charAt(sb.length() - 1);
        char first = piece.charAt(0);
        if (Character.isWhitespace(last) || Character.isWhitespace(first)
                || first == ',' || first == '.' || first == '!' || first == '?'
                || first == ';' || first == ':' || first == 'ฯ') {
            sb.append(piece);
        } else {
            sb.append(' ').append(piece);
        }
    }

    private static native int nativeVersion();
    private static native long nativeLoad(String asrPath, String vadPath, String[] errOut);
    private static native String[] nativeGetLanguages(long handle);
    private static native byte[] nativeTranscribe(long handle, String lang, int beam, float[] pcm, int length, String[] errOut);
    private static native void nativeFree(long handle);
}
