package chat.dclaze.tether.browser;

import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.SystemClock;

/** Short local cues; this class never opens a microphone or contacts a service. */
final class JoltSound implements AutoCloseable {
    enum Cue { ATTENTION, CONFIRM }
    private final AudioManager audio;
    private ToneGenerator tone;
    private long lastPlayed;

    JoltSound(Context context) { audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE); }

    boolean play(Cue cue, boolean enabled) {
        long now = SystemClock.elapsedRealtime();
        if (!enabled || audio == null || audio.getRingerMode() != AudioManager.RINGER_MODE_NORMAL
                || audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION) == 0
                || (lastPlayed != 0 && now - lastPlayed < 1500)) return false;
        try {
            if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 45);
            boolean started = tone.startTone(cue == Cue.CONFIRM
                    ? ToneGenerator.TONE_PROP_ACK : ToneGenerator.TONE_PROP_BEEP, 160);
            if (started) lastPlayed = now;
            return started;
        } catch (RuntimeException unavailable) { close(); return false; }
    }

    @Override public void close() { if (tone != null) { tone.release(); tone = null; } }
}
