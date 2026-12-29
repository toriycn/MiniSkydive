package ai.miniskydive.app.diagnostics;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/** App-private preferences; no system settings or audio routing changes. */
public final class CarCaptureConfig {
    public final boolean enabled;
    public final int channel, gainDb, thresholdDb;
    private CarCaptureConfig(boolean enabled, int channel, int gainDb, int thresholdDb) {
        this.enabled = enabled;
        this.channel = Math.max(0, Math.min(3, channel));
        this.gainDb = Math.max(0, Math.min(18, gainDb));
        this.thresholdDb = Math.max(-52, Math.min(-38, thresholdDb));
    }
    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("car_audio_v2", Context.MODE_PRIVATE);
    }
    public static CarCaptureConfig load(Context context) {
        SharedPreferences p = prefs(context);
        return new CarCaptureConfig(p.getBoolean("enabled", "auto8676p1_64_bsp_vm_tbox".equals(Build.DEVICE)),
            p.getInt("channel", 0), p.getInt("gain", 6), p.getInt("threshold", -46));
    }
    public static void save(Context context, boolean enabled, int channel, int gain, int threshold) {
        CarCaptureConfig c = new CarCaptureConfig(enabled, channel, gain, threshold);
        prefs(context).edit().putBoolean("enabled", c.enabled).putInt("channel", c.channel)
            .putInt("gain", c.gainDb).putInt("threshold", c.thresholdDb).apply();
    }
    public static float gainLinear(int gainDb) { return (float)Math.pow(10.0, gainDb / 20.0); }
    public static float[] extract(short[] pcm, int frames, int channels, int channel, float gain) {
        if (channels < 1 || channel < 0 || channel >= channels || frames < 0 || frames > pcm.length / channels)
            throw new IllegalArgumentException("invalid PCM layout");
        float[] out = new float[frames];
        for (int i = 0; i < frames; i++) out[i] = Math.max(-1f, Math.min(32767f/32768f, pcm[i*channels+channel]/32768f*gain));
        return out;
    }
}
