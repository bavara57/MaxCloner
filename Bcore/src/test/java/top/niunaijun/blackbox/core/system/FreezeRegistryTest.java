package top.niunaijun.blackbox.core.system;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class FreezeRegistryTest {
    private static class FakeClock implements FreezeRegistry.Clock {
        long now = 1_000_000;

        @Override
        public long now() {
            return now;
        }
    }

    @Test
    public void frozenUntilThawed() {
        FakeClock c = new FakeClock();
        FreezeRegistry r = new FreezeRegistry(c);
        r.freeze(0, new String[]{"a", "b"}, 60_000);
        assertTrue(r.isFrozen(0, "a"));
        assertTrue(r.isFrozen(0, "b"));
        assertFalse("other space is not affected", r.isFrozen(1, "a"));
        assertFalse("other package is not affected", r.isFrozen(0, "c"));
        r.thaw(0, new String[]{"a"});
        assertFalse(r.isFrozen(0, "a"));
        assertTrue(r.isFrozen(0, "b"));
    }

    @Test
    public void leaseExpiresByItselfSoACrashedCallerCannotLockClonesForever() {
        FakeClock c = new FakeClock();
        FreezeRegistry r = new FreezeRegistry(c);
        r.freeze(0, new String[]{"a"}, 60_000);
        c.now += 59_999;
        assertTrue(r.isFrozen(0, "a"));
        c.now += 2;
        assertFalse(r.isFrozen(0, "a"));
        assertTrue(r.isEmpty());
    }

    @Test
    public void renewingExtendsTheLease() {
        FakeClock c = new FakeClock();
        FreezeRegistry r = new FreezeRegistry(c);
        r.freeze(0, new String[]{"a"}, 60_000);
        c.now += 50_000;
        r.freeze(0, new String[]{"a"}, 60_000);
        c.now += 50_000;
        assertTrue(r.isFrozen(0, "a"));
    }

    @Test
    public void leaseIsCappedNoMatterWhatTheCallerAsks() {
        FakeClock c = new FakeClock();
        FreezeRegistry r = new FreezeRegistry(c);
        r.freeze(0, new String[]{"a"}, Long.MAX_VALUE);
        c.now += FreezeRegistry.MAX_LEASE_MS + 1;
        assertFalse(r.isFrozen(0, "a"));
    }

    @Test
    public void thawWithNoPackagesReleasesTheWholeSpaceOnly() {
        FakeClock c = new FakeClock();
        FreezeRegistry r = new FreezeRegistry(c);
        r.freeze(0, new String[]{"a", "b"}, 60_000);
        r.freeze(10, new String[]{"a"}, 60_000);
        r.thaw(0, null);
        assertFalse(r.isFrozen(0, "a"));
        assertFalse(r.isFrozen(0, "b"));
        assertTrue("space 10 must not match the prefix of space 1", r.isFrozen(10, "a"));
        r.freeze(1, new String[]{"x"}, 60_000);
        r.thaw(1, new String[0]);
        assertFalse(r.isFrozen(1, "x"));
        assertTrue(r.isFrozen(10, "a"));
    }

    @Test
    public void nullInputsAreIgnored() {
        FreezeRegistry r = new FreezeRegistry(new FakeClock());
        r.freeze(0, null, 1000);
        r.freeze(0, new String[]{null}, 1000);
        assertTrue(r.isEmpty());
    }
}
