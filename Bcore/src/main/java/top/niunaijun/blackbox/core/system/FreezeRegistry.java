package top.niunaijun.blackbox.core.system;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Packages that must not be started while a backup or restore is touching their files.
 *
 * Every entry is a lease: it expires on its own, so a crash of the app that asked for the freeze can never
 * leave a clone permanently unable to start. The caller keeps renewing the lease while it works. The state is
 * held in memory of the engine's service process, so a restart of that process also clears it.
 */
public final class FreezeRegistry {
    /** Longest lease honoured, whatever the caller asks for. */
    public static final long MAX_LEASE_MS = 30L * 60 * 1000;

    public interface Clock {
        long now();
    }

    private final Map<String, Long> mUntil = new HashMap<>();
    private final Clock mClock;

    public FreezeRegistry() {
        this(new Clock() {
            @Override
            public long now() {
                return System.currentTimeMillis();
            }
        });
    }

    public FreezeRegistry(Clock clock) {
        mClock = clock;
    }

    private static String key(int userId, String pkg) {
        return userId + ":" + pkg;
    }

    public synchronized void freeze(int userId, String[] packages, long leaseMs) {
        if (packages == null) return;
        long lease = Math.max(1000L, Math.min(leaseMs, MAX_LEASE_MS));
        long until = mClock.now() + lease;
        for (String p : packages) {
            if (p != null) mUntil.put(key(userId, p), until);
        }
    }

    /** Releases the given packages; a null or empty array releases every package of that user. */
    public synchronized void thaw(int userId, String[] packages) {
        if (packages == null || packages.length == 0) {
            String prefix = userId + ":";
            Iterator<String> it = mUntil.keySet().iterator();
            while (it.hasNext()) {
                if (it.next().startsWith(prefix)) it.remove();
            }
            return;
        }
        for (String p : packages) {
            if (p != null) mUntil.remove(key(userId, p));
        }
    }

    public synchronized boolean isFrozen(int userId, String pkg) {
        Long until = mUntil.get(key(userId, pkg));
        if (until == null) return false;
        if (mClock.now() >= until) {
            mUntil.remove(key(userId, pkg));
            return false;
        }
        return true;
    }

    public synchronized boolean isEmpty() {
        return mUntil.isEmpty();
    }
}
