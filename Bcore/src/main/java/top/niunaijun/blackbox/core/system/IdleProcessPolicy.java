package top.niunaijun.blackbox.core.system;

import java.util.List;

/**
 * Pure decision logic for reclaiming virtual-process slots. It has no Android
 * dependencies so it can be unit-tested on the JVM.
 *
 * Safety rule: only processes the Android framework itself classifies as
 * <i>cached</i> (importance >= {@link #IMPORTANCE_CACHED}) are ever eligible.
 * Anything visible, in the foreground, hosting a running service or bound to
 * a client has a lower importance value and is never touched.
 */
public final class IdleProcessPolicy {
    /** Same value as ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED (API 23+). */
    public static final int IMPORTANCE_CACHED = 400;

    private IdleProcessPolicy() {
    }

    public static final class Candidate {
        public final int pid;
        public final int bpid;
        public final int importance;
        /** Milliseconds (monotonic clock) of the last time the process was used. */
        public final long lastActiveMs;

        public Candidate(int pid, int bpid, int importance, long lastActiveMs) {
            this.pid = pid;
            this.bpid = bpid;
            this.importance = importance;
            this.lastActiveMs = lastActiveMs;
        }
    }

    public static boolean isEvictable(Candidate c, long nowMs, long minIdleMs) {
        if (c == null || c.pid <= 0) return false;
        if (c.importance < IMPORTANCE_CACHED) return false;
        return nowMs - c.lastActiveMs >= minIdleMs;
    }

    /**
     * Picks the single best process to stop: the least recently used evictable one.
     * Ties are broken by the higher importance value (less important to the system).
     *
     * @return the victim, or null when nothing may safely be stopped
     */
    public static Candidate pickVictim(List<Candidate> candidates, long nowMs, long minIdleMs) {
        Candidate best = null;
        if (candidates == null) return null;
        for (Candidate c : candidates) {
            if (!isEvictable(c, nowMs, minIdleMs)) continue;
            if (best == null
                    || c.lastActiveMs < best.lastActiveMs
                    || (c.lastActiveMs == best.lastActiveMs && c.importance > best.importance)) {
                best = c;
            }
        }
        return best;
    }
}
