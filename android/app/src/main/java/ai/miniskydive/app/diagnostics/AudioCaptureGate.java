package ai.miniskydive.app.diagnostics;

import java.util.concurrent.atomic.AtomicBoolean;

/** Excludes only MiniSkydive's own capture sessions; never changes system audio policy. */
public final class AudioCaptureGate {
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private AudioCaptureGate() {}
    public static boolean tryAcquire() { return BUSY.compareAndSet(false, true); }
    public static void release() { BUSY.set(false); }
}
