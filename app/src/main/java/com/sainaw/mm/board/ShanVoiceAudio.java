package com.sainaw.mm.board;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

final class ShanVoiceAudio {
    private static final int MIN_DURATION_MS = 100;
    private static final int MIN_OGG_PAYLOAD_BYTES = 28;

    final byte[] bytes;
    final String filename;
    final String mime;

    private ShanVoiceAudio(byte[] bytes, String filename, String mime) {
        this.bytes = bytes;
        this.filename = filename;
        this.mime = mime;
    }

    static boolean hasOggHeader(byte[] data) {
        return data != null && data.length >= 4
                && data[0] == 'O' && data[1] == 'g'
                && data[2] == 'g' && data[3] == 'S';
    }

    static void validatePcm(byte[] pcm, int rate) {
        if (pcm == null) throw new IllegalArgumentException("PCM must not be null");
        if (rate <= 0) throw new IllegalArgumentException("Sample rate must be positive");
        if ((pcm.length & 1) != 0) throw new IllegalArgumentException("PCM16 data must contain complete samples");
        if ((pcm.length / 2L) * 1000L < (long) rate * MIN_DURATION_MS) {
            throw new IllegalArgumentException("Audio must be at least 100 ms");
        }
        boolean nonzero = false;
        for (byte value : pcm) {
            if (value != 0) {
                nonzero = true;
                break;
            }
        }
        if (!nonzero) throw new IllegalArgumentException("Audio contains only digital zero");
    }

    static byte[] encodeWav(byte[] pcm, int rate) {
        if (pcm == null || (pcm.length & 1) != 0 || rate <= 0) {
            throw new IllegalArgumentException("PCM16 requires complete samples and a positive rate");
        }
        if (rate > Integer.MAX_VALUE / 2 || pcm.length > Integer.MAX_VALUE - 44) {
            throw new IllegalArgumentException("WAV header would overflow");
        }
        ByteBuffer out = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        out.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(36 + pcm.length);
        out.put(new byte[]{'W', 'A', 'V', 'E', 'f', 'm', 't', ' '}).putInt(16);
        out.putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2);
        out.putShort((short) 2).putShort((short) 16);
        out.put(new byte[]{'d', 'a', 't', 'a'}).putInt(pcm.length).put(pcm);
        return out.array();
    }

    static ShanVoiceAudio completed(byte[] pcm, int rate, byte[] ogg) {
        validatePcm(pcm, rate);
        if (ogg != null && ogg.length >= MIN_OGG_PAYLOAD_BYTES && hasOggHeader(ogg)) {
            return new ShanVoiceAudio(ogg, "speech.ogg", "audio/ogg");
        }
        return new ShanVoiceAudio(encodeWav(pcm, rate), "speech.wav", "audio/wav");
    }

    byte[] multipartHead(String boundary) {
        return ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + filename + "\"\r\nContent-Type: " + mime + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
    }
}
