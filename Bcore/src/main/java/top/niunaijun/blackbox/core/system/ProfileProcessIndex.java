package top.niunaijun.blackbox.core.system;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Process records indexed by the full virtual UID (profile + application).
 * The caller owns synchronization. Identity checks prevent a late death
 * callback from removing a newer process registered under the same key.
 */
final class ProfileProcessIndex<T> {
    private final Map<Integer, Map<String, T>> records = new HashMap<>();

    T get(int virtualUid, String processName) {
        Map<String, T> group = records.get(virtualUid);
        return group == null ? null : group.get(processName);
    }

    void put(int virtualUid, String processName, T record) {
        Map<String, T> group = records.get(virtualUid);
        if (group == null) {
            group = new HashMap<>();
            records.put(virtualUid, group);
        }
        group.put(processName, record);
    }

    boolean removeIfSame(int virtualUid, String processName, T expected) {
        Map<String, T> group = records.get(virtualUid);
        if (group == null || group.get(processName) != expected || expected == null) {
            return false;
        }
        group.remove(processName);
        if (group.isEmpty()) records.remove(virtualUid);
        return true;
    }

    List<T> snapshot(int virtualUid) {
        Map<String, T> group = records.get(virtualUid);
        return group == null ? new ArrayList<>() : new ArrayList<>(group.values());
    }

    List<T> removeAll(int virtualUid) {
        Map<String, T> group = records.remove(virtualUid);
        return group == null ? new ArrayList<>() : new ArrayList<>(group.values());
    }
}
