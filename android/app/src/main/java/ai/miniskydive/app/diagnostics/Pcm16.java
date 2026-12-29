package ai.miniskydive.app.diagnostics;

import java.io.*;
import java.util.Locale;

/** PCM frame processing independent of Android, including channel-wise WAV export. */
public final class Pcm16 {
    private Pcm16() {}
    public static String stats(short[] pcm, int frames, int channels, int channel) {
        if (frames <= 0) return "no samples";
        double sum = 0;
        long zeros = 0, clipped = 0;
        int peak = 0;
        for (int i = 0; i < frames; i++) {
            int v = pcm[i * channels + channel];
            int abs = Math.abs(v);
            peak = Math.max(peak, abs);
            sum += (double) v * v;
            if (v == 0) zeros++;
            if (abs >= 32767) clipped++;
        }
        return String.format(Locale.US, "RMS %.1f dBFS | peak %.1f dBFS | zero %.2f%% | clip %.2f%%",
            db(Math.sqrt(sum / frames)), db(peak), 100.0 * zeros / frames, 100.0 * clipped / frames);
    }
    private static double db(double v) { return v == 0 ? Double.NEGATIVE_INFINITY : 20 * Math.log10(v / 32768.0); }

    /** Standard mono WAV; channel=-1 writes interleaved PCM with extensible header for >2 channels.
     * Indexed channels have no known speaker positions, so dwChannelMask is 0. */
    public static void wav(File file, short[] pcm, int frames, int channels, int rate, int channel) throws IOException {
        int outChannels = channel < 0 ? channels : 1;
        int dataBytes = Math.multiplyExact(Math.multiplyExact(frames, outChannels), 2);
        boolean ext = outChannels > 2;
        int fmtSize = ext ? 40 : 16;
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file)))) {
            out.writeBytes("RIFF"); le32(out, 20 + fmtSize + dataBytes); out.writeBytes("WAVE");
            out.writeBytes("fmt "); le32(out, fmtSize); le16(out, ext ? 0xfffe : 1);
            le16(out, outChannels); le32(out, rate); le32(out, rate * outChannels * 2);
            le16(out, outChannels * 2); le16(out, 16);
            if (ext) {
                le16(out, 22); le16(out, 16); le32(out, 0);
                // KSDATAFORMAT_SUBTYPE_PCM GUID in little-endian representation
                out.write(new byte[]{1,0,0,0,0,0,16,0,(byte)128,0,0,(byte)170,0,56,(byte)155,113});
            }
            out.writeBytes("data"); le32(out, dataBytes);
            for (int i = 0; i < frames; i++) {
                if (channel < 0) {
                    for (int c = 0; c < channels; c++) le16(out, pcm[i * channels + c]);
                } else le16(out, pcm[i * channels + channel]);
            }
        }
    }
    private static void le16(DataOutputStream out, int n) throws IOException { out.writeByte(n); out.writeByte(n >>> 8); }
    private static void le32(DataOutputStream out, int n) throws IOException { le16(out,n); le16(out,n >>> 16); }
}
