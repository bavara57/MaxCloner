package top.niunaijun.blackbox.core.system;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.IBActivityThread;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.notification.BNotificationManagerService;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.core.system.user.BUserHandle;
import top.niunaijun.blackbox.entity.AppConfig;
import top.niunaijun.blackbox.proxy.ProxyManifest;
import top.niunaijun.blackbox.utils.FileUtils;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.ApplicationThreadCompat;
import top.niunaijun.blackbox.utils.compat.BundleCompat;
import top.niunaijun.blackbox.utils.provider.ProviderCall;


public class BProcessManagerService implements ISystemService {
    public static final String TAG = "BProcessManager";

    public static BProcessManagerService sBProcessManagerService = new BProcessManagerService();
    private final Map<Integer, Map<String, ProcessRecord>> mProcessMap = new HashMap<>();
    private final List<ProcessRecord> mPidsSelfLocked = new ArrayList<>();
    private final Object mProcessLock = new Object();
    private final FreezeRegistry mFreeze = new FreezeRegistry();

    public static BProcessManagerService get() {
        return sBProcessManagerService;
    }

    /**
     * Backup/restore support: stops the given packages and refuses to start them until [thawPackages] or until
     * the lease runs out. Callers renew the lease while they work.
     */
    public void freezePackages(int userId, String[] packages, long leaseMs) {
        if (packages == null) return;
        mFreeze.freeze(userId, packages, leaseMs);
        for (String p : packages) {
            if (p != null) killPackageAsUser(p, userId);
        }
    }

    public void thawPackages(int userId, String[] packages) {
        mFreeze.thaw(userId, packages);
    }

    public ProcessRecord startProcessLocked(String packageName, String processName, int userId, int bpid, int callingPid) {
        if (mFreeze.isFrozen(userId, packageName)) {
            Slog.w(TAG, "Refusing to start " + packageName + " in space " + userId + ": a backup or restore is working on its files");
            return null;
        }
        ApplicationInfo info = BPackageManagerService.get().getApplicationInfo(packageName, 0, userId);
        if (info == null)
            return null;
        ProcessRecord app;
        int buid = BUserHandle.getUid(userId, BPackageManagerService.get().getAppId(packageName));
        synchronized (mProcessLock) {
            Map<String, ProcessRecord> bProcess = mProcessMap.get(buid);

            if (bProcess == null) {
                bProcess = new HashMap<>();
            }
            if (bpid == -1) {
                app = bProcess.get(processName);
                if (app != null) {
                    if (app.initLock != null) {
                        app.initLock.block();
                    }
                    if (app.bActivityThread != null) {
                        app.touch();
                        return app;
                    }
                }
                bpid = getUsingBPidL();
                if (bpid == -1) {
                    // All slots are taken. Stop the least recently used process that the
                    // system itself already treats as cached; never touch visible or
                    // service-hosting processes.
                    bpid = reclaimIdleSlotL();
                }
                Slog.d(TAG, "init bUid = " + buid + ", bPid = " + bpid);
            }
            if (bpid == -1) {
                Slog.w(TAG, "No free process slot and nothing idle to stop; refusing to start " + processName);
                return null;
            }
            app = new ProcessRecord(info, processName);
            app.uid = Process.myUid();
            app.bpid = bpid;
            app.buid = BPackageManagerService.get().getAppId(packageName);
            app.callingBUid = getBUidByPidOrPackageName(callingPid, packageName);
            app.userId = userId;

            bProcess.put(processName, app);
            mPidsSelfLocked.add(app);

            synchronized (mProcessMap) {
                mProcessMap.put(buid, bProcess);
            }
            if (!initAppProcessL(app)) {
                
                bProcess.remove(processName);
                mPidsSelfLocked.remove(app);
                app = null;
            } else {
                app.pid = getPid(BlackBoxCore.getContext(), ProxyManifest.getProcessName(app.bpid));
            }
        }
        return app;
    }

    private int getUsingBPidL() {
        ActivityManager manager = (ActivityManager) BlackBoxCore.getContext().getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> runningAppProcesses = manager.getRunningAppProcesses();
        Set<Integer> usingPs = new HashSet<>();
        for (ActivityManager.RunningAppProcessInfo runningAppProcess : runningAppProcesses) {
            int i = parseBPid(runningAppProcess.processName);
            usingPs.add(i);
        }
        for (int i = 0; i < ProxyManifest.FREE_COUNT; i++) {
            if (usingPs.contains(i)) {
                continue;
            }
            return i;
        }
        return -1;
    }

    /** Minimum time a cached process must have been unused before it may be stopped. */
    private static final long MIN_IDLE_MS = 30_000L;

    private Map<Integer, Integer> importanceByPid() {
        Map<Integer, Integer> result = new HashMap<>();
        try {
            ActivityManager manager = (ActivityManager) BlackBoxCore.getContext().getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> infos = manager.getRunningAppProcesses();
            if (infos != null) {
                for (ActivityManager.RunningAppProcessInfo info : infos) {
                    result.put(info.pid, info.importance);
                }
            }
        } catch (Throwable e) {
            Slog.w(TAG, "importanceByPid failed: " + e.getMessage());
        }
        return result;
    }

    private List<IdleProcessPolicy.Candidate> collectCandidatesL() {
        Map<Integer, Integer> importance = importanceByPid();
        List<IdleProcessPolicy.Candidate> list = new ArrayList<>();
        synchronized (mPidsSelfLocked) {
            for (ProcessRecord r : mPidsSelfLocked) {
                Integer imp = importance.get(r.pid);
                if (imp == null) continue; // unknown state: never treat as idle
                list.add(new IdleProcessPolicy.Candidate(r.pid, r.bpid, imp, r.lastActiveMs));
            }
        }
        return list;
    }

    /** Stops one idle (cached, unused) process and returns its freed slot, or -1. */
    private int reclaimIdleSlotL() {
        IdleProcessPolicy.Candidate victim = IdleProcessPolicy.pickVictim(
                collectCandidatesL(), SystemClock.elapsedRealtime(), MIN_IDLE_MS);
        if (victim == null) {
            return -1;
        }
        ProcessRecord record = findProcessByPid(victim.pid);
        if (record == null) {
            return -1;
        }
        Slog.i(TAG, "Slots exhausted; stopping idle process " + record.processName
                + " (user " + record.userId + ", bpid " + record.bpid + ")");
        record.kill();
        onProcessDie(record);
        for (int i = 0; i < 30; i++) {
            int free = getUsingBPidL();
            if (free != -1) {
                return free;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return -1;
    }

    /**
     * Stops every process that the system reports as cached and that has been unused for at
     * least {@code minIdleMs}. Foreground, visible and service-hosting processes are untouched.
     *
     * @return number of processes stopped
     */
    public int trimIdleProcesses(long minIdleMs) {
        int stopped = 0;
        synchronized (mProcessLock) {
            long now = SystemClock.elapsedRealtime();
            for (IdleProcessPolicy.Candidate c : collectCandidatesL()) {
                if (!IdleProcessPolicy.isEvictable(c, now, Math.max(0, minIdleMs))) continue;
                ProcessRecord record = findProcessByPid(c.pid);
                if (record == null) continue;
                record.kill();
                onProcessDie(record);
                stopped++;
            }
        }
        return stopped;
    }

    /** JSON snapshot used by the UI: slot usage and one entry per running virtual process. */
    public String getProcessStatsJson() {
        JSONObject root = new JSONObject();
        try {
            Map<Integer, Integer> importance = importanceByPid();
            JSONArray arr = new JSONArray();
            long now = SystemClock.elapsedRealtime();
            synchronized (mPidsSelfLocked) {
                for (ProcessRecord r : mPidsSelfLocked) {
                    JSONObject o = new JSONObject();
                    o.put("userId", r.userId);
                    o.put("package", r.getPackageName());
                    o.put("process", r.processName);
                    o.put("pid", r.pid);
                    o.put("bpid", r.bpid);
                    Integer imp = importance.get(r.pid);
                    o.put("importance", imp == null ? -1 : imp);
                    o.put("idleMs", Math.max(0, now - r.lastActiveMs));
                    arr.put(o);
                }
            }
            root.put("slotsTotal", ProxyManifest.FREE_COUNT);
            root.put("processes", arr);
        } catch (Throwable e) {
            Slog.w(TAG, "getProcessStatsJson failed: " + e.getMessage());
        }
        return root.toString();
    }

    public void restartAppProcess(String packageName, String processName, int userId) {
        synchronized (mProcessLock) {
            int callingUid = Binder.getCallingUid();
            int callingPid = Binder.getCallingPid();
            ProcessRecord app = findProcessByPid(callingPid);;
            if (app == null) {
                String stubProcessName = getProcessName(BlackBoxCore.getContext(), callingPid);
                int bpid = parseBPid(stubProcessName);
                startProcessLocked(packageName, processName, userId, bpid, callingPid);
            }
        }
    }

    private int parseBPid(String stubProcessName) {
        String prefix;
        if (stubProcessName == null) {
            return -1;
        } else {
            prefix = BlackBoxCore.getHostPkg() + ":p";
        }
        if (stubProcessName.startsWith(prefix)) {
            try {
                return Integer.parseInt(stubProcessName.substring(prefix.length()));
            } catch (NumberFormatException e) {
                
            }
        }
        return -1;
    }

    private boolean initAppProcessL(ProcessRecord record) {
        Log.d(TAG, "initProcess: " + record.processName);
        AppConfig appConfig = record.getClientConfig();
        Bundle bundle = new Bundle();
        bundle.putParcelable(AppConfig.KEY, appConfig);
        Bundle init = ProviderCall.callSafely(record.getProviderAuthority(), "_Black_|_init_process_", null, bundle);
        IBinder appThread = BundleCompat.getBinder(init, "_Black_|_client_");
        if (appThread == null || !appThread.isBinderAlive()) {
            return false;
        }
        attachClientL(record, appThread);

        createProc(record);
        return true;
    }

    private void attachClientL(final ProcessRecord app, final IBinder appThread) {
        IBActivityThread activityThread = IBActivityThread.Stub.asInterface(appThread);
        if (activityThread == null) {
            app.kill();
            return;
        }
        try {
            appThread.linkToDeath(new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    Log.d(TAG, "App Died: " + app.processName);
                    appThread.unlinkToDeath(this, 0);
                    onProcessDie(app);
                }
            }, 0);
        } catch (RemoteException e) {
            e.printStackTrace();
        }
        app.bActivityThread = activityThread;
        try {
            app.appThread = ApplicationThreadCompat.asInterface(activityThread.getActivityThread());
        } catch (RemoteException e) {
            e.printStackTrace();
        }
        app.initLock.open();
    }

    public void onProcessDie(ProcessRecord record) {
        synchronized (mProcessLock) {
            if (record.dead) {
                return;
            }
            record.dead = true;
            record.kill();
            Map<String, ProcessRecord> process = mProcessMap.get(record.buid);
            if (process != null) {
                // Only remove our own record: a replacement for the same process name may
                // already have been registered in another slot.
                if (process.get(record.processName) == record) {
                    process.remove(record.processName);
                }
                if (process.isEmpty()) {
                    mProcessMap.remove(record.buid);
                }
            }
            mPidsSelfLocked.remove(record);

            removeProc(record);
            BNotificationManagerService.get().deletePackageNotification(record.getPackageName(), record.userId);
        }
    }

    public ProcessRecord findProcessRecord(String packageName, String processName, int userId) {
        synchronized (mProcessMap) {
            int appId = BPackageManagerService.get().getAppId(packageName);
            int buid = BUserHandle.getUid(userId, appId);
            Map<String, ProcessRecord> processRecordMap = mProcessMap.get(buid);
            if (processRecordMap == null)
                return null;
            return processRecordMap.get(processName);
        }
    }

    public void killAllByPackageName(String packageName) {
        synchronized (mProcessLock) {
            synchronized (mPidsSelfLocked) {
                List<ProcessRecord> tmp = new ArrayList<>(mPidsSelfLocked);
                int appId = BPackageManagerService.get().getAppId(packageName);
                for (ProcessRecord processRecord : mPidsSelfLocked) {
                    int appId1 = BUserHandle.getAppId(processRecord.buid);
                    if (appId == appId1) {
                        mProcessMap.remove(processRecord.buid);
                        tmp.remove(processRecord);
                        processRecord.kill();
                    }
                }
                mPidsSelfLocked.clear();
                mPidsSelfLocked.addAll(tmp);
            }
        }
    }

    public void killPackageAsUser(String packageName, int userId) {
        synchronized (mProcessLock) {
            int buid = BUserHandle.getUid(userId, BPackageManagerService.get().getAppId(packageName));
            Map<String, ProcessRecord> process = mProcessMap.get(buid);
            if (process == null)
                return;
            for (ProcessRecord value : process.values()) {
                value.kill();
                mPidsSelfLocked.remove(value);
            }
            mProcessMap.remove(buid);
        }
    }

    public List<ProcessRecord> getPackageProcessAsUser(String packageName, int userId) {
        synchronized (mProcessMap) {
            int buid = BUserHandle.getUid(userId, BPackageManagerService.get().getAppId(packageName));
            Map<String, ProcessRecord> process = mProcessMap.get(buid);
            if (process == null)
                return new ArrayList<>();
            return new ArrayList<>(process.values());
        }
    }

    public int getBUidByPidOrPackageName(int pid, String packageName) {
        ProcessRecord callingProcess = findProcessByPid(pid);
        if (callingProcess == null) {
            return BPackageManagerService.get().getAppId(packageName);
        }
        return BUserHandle.getAppId(callingProcess.buid);
    }

    public int getUserIdByCallingPid(int callingPid) {
        ProcessRecord callingProcess = findProcessByPid(callingPid);
        if (callingProcess == null) {
            return 0;
        }
        return callingProcess.userId;
    }

    public ProcessRecord findProcessByPid(int pid) {
        synchronized (mPidsSelfLocked) {
            for (ProcessRecord processRecord : mPidsSelfLocked) {
                if (processRecord.pid == pid)
                    return processRecord;
            }
            return null;
        }
    }

    private static String getProcessName(Context context, int pid) {
        String processName = null;
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        for (ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
            if (info.pid == pid) {
                processName = info.processName;
                break;
            }
        }
        if (processName == null) {
            throw new RuntimeException("processName = null");
        }
        return processName;
    }

    public static int getPid(Context context, String processName) {
        try {
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> runningAppProcesses = manager.getRunningAppProcesses();
            for (ActivityManager.RunningAppProcessInfo runningAppProcess : runningAppProcesses) {
                if (runningAppProcess.processName.equals(processName)) {
                    return runningAppProcess.pid;
                }
            }
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return -1;
    }

    private static void createProc(ProcessRecord record) {
        File cmdline = new File(BEnvironment.getProcDir(record.bpid), "cmdline");
        try {
            FileUtils.writeToFile(record.processName.getBytes(), cmdline);
        } catch (IOException ignored) {
        }
    }

    private static void removeProc(ProcessRecord record) {
        FileUtils.deleteDir(BEnvironment.getProcDir(record.bpid));
    }

    @Override
    public void systemReady() {
        FileUtils.deleteDir(BEnvironment.getProcDir());
    }
}
