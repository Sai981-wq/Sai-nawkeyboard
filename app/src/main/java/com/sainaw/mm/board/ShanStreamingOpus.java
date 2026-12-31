package com.sainaw.mm.board;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.TimeoutException;

final class ShanStreamingOpus implements AutoCloseable {
    private static final String MIME = "audio/opus";
    private static final int BIT_RATE = 32_000;
    private static final int MAX_PENDING_BYTES = 6_400;
    private static final int MAX_OUTPUT_BYTES = 8 * 1024 * 1024;
    private static final long FINISH_TIMEOUT_MS = 150;

    private final File temp;
    private final MediaCodec codec;
    private final MediaMuxer muxer;
    private final int rate;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private byte[] pending = new byte[MAX_PENDING_BYTES];
    private int pendingSize;
    private long submittedSamples;
    private int track = -1;
    private boolean muxerStarted;
    private boolean inputEos;
    private boolean outputEos;
    private boolean finishing;
    private boolean closed;
    private boolean finished;

    static ShanStreamingOpus open(Context context, int rate) throws Exception {
        if (Build.VERSION.SDK_INT < 29) {
            throw new UnsupportedOperationException("Ogg muxing requires Android API 29+");
        }
        if (context == null) throw new IllegalArgumentException("Context must not be null");
        if (rate <= 0) throw new IllegalArgumentException("Sample rate must be positive");
        return new ShanStreamingOpus(context, rate);
    }

    private ShanStreamingOpus(Context context, int rate) throws Exception {
        File created = File.createTempFile("shan-stream-opus-", ".ogg", context.getCacheDir());
        MediaCodec c = null;
        MediaMuxer m = null;
        try {
            c = createCodec(rate);
            m = new MediaMuxer(created.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG);
        } catch (Exception | Error e) {
            if (m != null) try { m.release(); } catch (RuntimeException ignored) { }
            if (c != null) {
                try { c.stop(); } catch (RuntimeException ignored) { }
                try { c.release(); } catch (RuntimeException ignored) { }
            }
            created.delete();
            throw e;
        }
        this.temp = created;
        this.rate = rate;
        this.codec = c;
        this.muxer = m;
    }

    private static MediaCodec createCodec(int rate) throws Exception {
        MediaFormat format = MediaFormat.createAudioFormat(MIME, rate, 1);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192);
        format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
        MediaCodec encoder = MediaCodec.createEncoderByType(MIME);
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            return encoder;
        } catch (Exception | Error e) {
            try { encoder.release(); } catch (RuntimeException ignored) { }
            throw e;
        }
    }

    synchronized void write(byte[] data, int offset, int count) throws Exception {
        ensureWritable();
        if (data == null || offset < 0 || count < 0 || offset > data.length - count) {
            throw new IllegalArgumentException("Invalid PCM slice");
        }
        if ((count & 1) != 0) throw new IllegalArgumentException("PCM16 slices must have even byte length");
        if (count == 0) return;

        drainAvailable(0);
        pumpAvailableInput(0);
        if (count > MAX_PENDING_BYTES - pendingSize) {
            throw new IllegalStateException("Opus encoder backlog exceeded 200 ms");
        }
        System.arraycopy(data, offset, pending, pendingSize, count);
        pendingSize += count;
        pumpAvailableInput(0);
        drainAvailable(0);
    }

    synchronized byte[] finish() throws Exception {
        ensureWritable();
        finishing = true;
        long deadline = SystemClock.elapsedRealtime() + FINISH_TIMEOUT_MS;
        while (!inputEos || !outputEos) {
            long now = SystemClock.elapsedRealtime();
            if (now >= deadline) throw new TimeoutException("Opus finalization exceeded 150 ms");
            long waitUs = Math.min(1000, Math.max(0, (deadline - now) * 1000));
            pumpAvailableInput(waitUs);
            drainAvailable(waitUs);
        }
        if (!muxerStarted) throw new IllegalStateException("Encoder produced no Ogg track");
        muxer.stop();
        muxerStarted = false;
        finished = true;
        if (temp.length() < 32 || temp.length() > MAX_OUTPUT_BYTES) {
            throw new IllegalStateException("Invalid Ogg output size");
        }
        try (FileInputStream in = new FileInputStream(temp);
             ByteArrayOutputStream out = new ByteArrayOutputStream((int) temp.length())) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() > MAX_OUTPUT_BYTES - n) {
                    throw new IllegalStateException("Ogg output too large");
                }
                out.write(buf, 0, n);
            }
            byte[] bytes = out.toByteArray();
            if (!ShanVoiceAudio.hasOggHeader(bytes)) {
                throw new IllegalStateException("Muxer did not create an Ogg stream");
            }
            return bytes;
        } finally {
            close();
        }
    }

    private void pumpAvailableInput(long waitUs) {
        if (inputEos || (!finishing && pendingSize == 0)) return;
        int index = codec.dequeueInputBuffer(waitUs);
        if (index < 0) return;
        ByteBuffer in = codec.getInputBuffer(index);
        if (in == null) throw new IllegalStateException("Encoder returned no input buffer");
        in.clear();
        int count = Math.min(pendingSize, in.remaining()) & ~1;
        long pts = submittedSamples * 1_000_000L / rate;
        if (count > 0) {
            in.put(pending, 0, count);
            codec.queueInputBuffer(index, 0, count, pts, 0);
            submittedSamples += count / 2L;
            pendingSize -= count;
            if (pendingSize > 0) System.arraycopy(pending, count, pending, 0, pendingSize);
        } else if (finishing && pendingSize == 0) {
            codec.queueInputBuffer(index, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            inputEos = true;
        } else {
            codec.queueInputBuffer(index, 0, 0, pts, 0);
            throw new IllegalStateException("Encoder input capacity cannot hold a PCM16 sample");
        }
    }

    private void drainAvailable(long waitUs) {
        for (int i = 0; i < 8; i++) {
            int index = codec.dequeueOutputBuffer(info, waitUs);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxerStarted) throw new IllegalStateException("Output format changed twice");
                track = muxer.addTrack(codec.getOutputFormat());
                muxer.start();
                muxerStarted = true;
            } else if (index >= 0) {
                try {
                    ByteBuffer out = codec.getOutputBuffer(index);
                    if (out == null) throw new IllegalStateException("Encoder returned no output buffer");
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (!muxerStarted) throw new IllegalStateException("Sample before output format");
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        muxer.writeSampleData(track, out, info);
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputEos = true;
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
            }
        }
    }

    private void ensureWritable() {
        if (closed || finished) throw new IllegalStateException("Encoder is closed");
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        if (muxerStarted) try { muxer.stop(); } catch (RuntimeException ignored) { }
        try { muxer.release(); } catch (RuntimeException ignored) { }
        try { codec.stop(); } catch (RuntimeException ignored) { }
        try { codec.release(); } catch (RuntimeException ignored) { }
        temp.delete();
        pending = Arrays.copyOf(pending, 0);
    }
}

