package top.niunaijun.blackbox.core.system;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import top.niunaijun.blackbox.core.system.IdleProcessPolicy.Candidate;

public class IdleProcessPolicyTest {
    private static final long NOW = 1_000_000L;
    private static final long MIN_IDLE = 30_000L;

    private static Candidate c(int pid, int bpid, int importance, long lastActive) {
        return new Candidate(pid, bpid, importance, lastActive);
    }

    @Test
    public void foregroundVisibleAndServiceProcessesAreNeverEvictable() {
        // 100 foreground, 125 foreground service, 200 visible, 300 service
        for (int importance : new int[]{100, 125, 200, 230, 300}) {
            assertFalse("importance " + importance,
                    IdleProcessPolicy.isEvictable(c(10, 1, importance, 0), NOW, MIN_IDLE));
        }
    }

    @Test
    public void cachedAndLongIdleIsEvictable() {
        assertTrue(IdleProcessPolicy.isEvictable(c(10, 1, 400, NOW - 60_000), NOW, MIN_IDLE));
        assertTrue(IdleProcessPolicy.isEvictable(c(10, 1, 500, NOW - 60_000), NOW, MIN_IDLE));
    }

    @Test
    public void recentlyUsedCachedProcessIsKept() {
        assertFalse(IdleProcessPolicy.isEvictable(c(10, 1, 400, NOW - 5_000), NOW, MIN_IDLE));
    }

    @Test
    public void invalidPidIsNeverEvictable() {
        assertFalse(IdleProcessPolicy.isEvictable(c(0, 1, 400, 0), NOW, MIN_IDLE));
        assertFalse(IdleProcessPolicy.isEvictable(null, NOW, MIN_IDLE));
    }

    @Test
    public void picksLeastRecentlyUsedAmongCached() {
        List<Candidate> list = Arrays.asList(
                c(1, 1, 100, 0),                 // foreground: protected even though oldest
                c(2, 2, 400, NOW - 120_000),
                c(3, 3, 400, NOW - 300_000),     // oldest cached -> victim
                c(4, 4, 500, NOW - 90_000));
        Candidate v = IdleProcessPolicy.pickVictim(list, NOW, MIN_IDLE);
        assertNotNull(v);
        assertEquals(3, v.pid);
    }

    @Test
    public void tieBrokenByHigherImportanceValue() {
        List<Candidate> list = Arrays.asList(
                c(2, 2, 400, NOW - 100_000),
                c(3, 3, 500, NOW - 100_000));
        assertEquals(3, IdleProcessPolicy.pickVictim(list, NOW, MIN_IDLE).pid);
    }

    @Test
    public void returnsNullWhenNothingMaySafelyBeStopped() {
        List<Candidate> list = new ArrayList<>();
        list.add(c(1, 1, 100, 0));
        list.add(c(2, 2, 300, 0));
        list.add(c(3, 3, 400, NOW - 1_000));   // cached but used a second ago
        assertNull(IdleProcessPolicy.pickVictim(list, NOW, MIN_IDLE));
        assertNull(IdleProcessPolicy.pickVictim(new ArrayList<Candidate>(), NOW, MIN_IDLE));
        assertNull(IdleProcessPolicy.pickVictim(null, NOW, MIN_IDLE));
    }
}
