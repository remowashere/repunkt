package com.repunkt.alarms;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.ToneGenerator;
import android.util.Log;

/**
 * The fallback alarm sound, made in code so it cannot be missing: a looping "beep-beep-beep-beep,
 * pause" on the alarm stream. Used when the chosen ringtone cannot be loaded or stops with an error
 * (for example before the phone is unlocked, when the media store is not readable yet).
 * If even this fails, a ToneGenerator tone is the last resort.
 */
final class Tone {
    private static final int RATE = 22050;
    private AudioTrack track;
    private ToneGenerator gen;

    void start(float volume) {
        try {
            short[] pcm = pattern();
            track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.length * 2)
                .build();
            track.write(pcm, 0, pcm.length);
            track.setLoopPoints(0, pcm.length, -1);
            track.setVolume(volume);
            track.play();
            Log.i(Store.TAG, "playing built-in tone");
        } catch (Exception e) {
            Log.e(Store.TAG, "built-in tone failed, using ToneGenerator", e);
            release();
            try {
                gen = new ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME);
                gen.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK);
            } catch (Exception e2) { Log.e(Store.TAG, "ToneGenerator failed too", e2); }
        }
    }

    void volume(float v) {
        try { if (track != null) track.setVolume(v); } catch (Exception ignored) { }
    }

    void release() {
        try { if (track != null) { track.stop(); track.release(); } } catch (Exception ignored) { }
        track = null;
        try { if (gen != null) { gen.stopTone(); gen.release(); } } catch (Exception ignored) { }
        gen = null;
    }

    /** One second: four short 1 kHz beeps with soft edges, then silence. */
    private static short[] pattern() {
        short[] s = new short[RATE];
        int beep = RATE / 10, gap = RATE / 20, fade = RATE / 400;
        for (int b = 0; b < 4; b++) {
            int start = b * (beep + gap);
            for (int i = 0; i < beep; i++) {
                double env = Math.min(1.0, Math.min(i, beep - 1 - i) / (double) fade);
                double v = Math.sin(2 * Math.PI * 1000 * i / RATE) * 0.9 * env;
                s[start + i] = (short) (v * Short.MAX_VALUE);
            }
        }
        return s;
    }
}
