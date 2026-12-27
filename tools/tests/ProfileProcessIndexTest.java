package top.niunaijun.blackbox.core.system;

import java.util.List;

/** Standalone Java test; does not require Android SDK or external dependencies. */
public final class ProfileProcessIndexTest {
    private static int assertions;

    private static void check(boolean ok, String message) {
        assertions++;
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        ProfileProcessIndex<Object> index = new ProfileProcessIndex<>();
        // Two distinct virtual UIDs for the same app ID in user 0 and user 1.
        int first = 10001;
        int second = 110001;
        String process = "sample.app";
        Object a = new Object(), b = new Object(), replacement = new Object();
        Object service = new Object();
        check(index.get(first, process) == null, "missing process");
        index.put(first, process, a);
        index.put(second, process, b);
        index.put(first, process + ":service", service);
        check(index.get(first, process) == a, "first profile independent");
        check(index.get(second, process) == b, "second profile independent");
        check(index.snapshot(first).size() == 2, "multiple processes in a profile");
        index.put(first, process, replacement);
        check(!index.removeIfSame(first, process, a), "late callback cannot remove replacement");
        check(index.get(first, process) == replacement, "replacement remains");
        check(!index.removeIfSame(first, process, null), "null record rejected");
        check(index.removeIfSame(first, process, replacement), "current callback removes its own process");
        check(index.get(second, process) == b, "other profile survives death");
        check(index.snapshot(first).size() == 1, "other process in same profile survives");
        List<Object> copy = index.snapshot(second);
        copy.clear();
        check(index.get(second, process) == b, "snapshot cannot mutate live state");
        check(index.removeAll(first).size() == 1, "stop first profile only");
        check(index.snapshot(first).isEmpty(), "first profile stopped");
        check(index.get(second, process) == b, "second profile remains");
        check(index.removeAll(first).isEmpty(), "repeated stop is harmless");
        check(index.removeIfSame(second, process, b), "last process removed");
        check(index.snapshot(second).isEmpty(), "last group cleaned");
        System.out.println("PASS: " + assertions + " assertions");
    }
}
