package top.niunaijun.blackbox.core.system;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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
    private final ProfileProcessIndex<ProcessRecord> mProcessMap = new ProfileProcessIndex<>();
    private final List<ProcessRecord> mPidsSelfLocked = new ArrayList<>();
    private final Object mProcessLock = new Object();

    public static BProcessManagerService get() {
        return sBProcessManagerService;
    }

    public ProcessRecord startProcessLocked(String packageName, String processName, int userId, int bpid, int callingPid) {
        ApplicationInfo info = BPackageManagerService.get().getApplicationInfo(packageName, 0, userId);
        if (info == null)
            return null;
        ProcessRecord app;
        int buid = BUserHandle.getUid(userId, BPackageManagerService.get().getAppId(packageName));
        synchronized (mProcessLock) {
            app = mProcessMap.get(buid, processName);
            if (app != null) {
                if (app.bActivityThread != null && app.bActivityThread.asBinder().isBinderAlive()) {
                    // Never replace a live record with a competing restart on another slot.
                    if (bpid == -1 || bpid == app.bpid) return app;
                    Log.e(TAG, "MC_PROCESS_RESTART_CONFLICT profile=" + userId);
                    return null;
                }
                // Stale records must not reserve a slot or another profile's process.
                mProcessMap.removeIfSame(buid, processName, app);
                mPidsSelfLocked.remove(app);
                removeProc(app);
            }
            if (bpid == -1) {
                bpid = getUsingBPidL();
                Slog.d(TAG, "init bUid = " + buid + ", bPid = " + bpid);
            }
            if (bpid < 0 || bpid >= ProxyManifest.FREE_COUNT) {
                Log.e(TAG, "MC_PROCESS_NO_SLOT profile=" + userId);
                return null;
            }
            // An explicit restart must not overwrite a slot reserved by another live record.
            for (ProcessRecord existing : mPidsSelfLocked) {
                if (existing.bpid == bpid) {
                    Log.e(TAG, "MC_PROCESS_SLOT_IN_USE profile=" + userId + " slot=" + bpid);
                    return null;
                }
            }
            app = new ProcessRecord(info, processName);
            app.uid = Process.myUid();
            app.bpid = bpid;
            app.buid = BPackageManagerService.get().getAppId(packageName);
            app.callingBUid = getBUidByPidOrPackageName(callingPid, packageName);
            app.userId = userId;
            mProcessMap.put(buid, processName, app);
            mPidsSelfLocked.add(app);

            boolean initialized = false;
            try {
                initialized = initAppProcessL(app);
                if (!initialized) return null;
                Log.i(TAG, "MC_PROCESS_READY profile=" + userId + " slot=" + bpid);
                return app;
            } catch (RuntimeException e) {
                Log.e(TAG, "MC_PROCESS_INIT_FAILED profile=" + userId + " slot=" + bpid, e);
                return null;
            } finally {
                app.initLock.open();
                if (!initialized) {
                    mProcessMap.removeIfSame(buid, processName, app);
                    mPidsSelfLocked.remove(app);
                }
            }
        }
    }

    private int getUsingBPidL() {
        ActivityManager manager = (ActivityManager) BlackBoxCore.getContext().getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> runningAppProcesses =
                manager == null ? null : manager.getRunningAppProcesses();
        Set<Integer> usingPs = new HashSet<>();
        if (runningAppProcesses != null) {
            for (ActivityManager.RunningAppProcessInfo runningAppProcess : runningAppProcesses) {
                usingPs.add(parseBPid(runningAppProcess.processName));
            }
        }
        for (ProcessRecord record : mPidsSelfLocked) {
            usingPs.add(record.bpid);
        }
        for (int i = 0; i < ProxyManifest.FREE_COUNT; i++) {
            if (usingPs.contains(i)) {
                continue;
            }
            return i;
        }
        return -1;
    }

    public void restartAppProcess(String packageName, String processName, int userId) {
        synchronized (mProcessLock) {
            int callingUid = Binder.getCallingUid();
            int callingPid = Binder.getCallingPid();
            ProcessRecord app = findProcessByPid(callingPid);;
            if (app == null) {
                String stubProcessName = getProcessName(BlackBoxCore.getContext(), callingPid);
                int bpid = parseBPid(stubProcessName);
                if (bpid >= 0 && bpid < ProxyManifest.FREE_COUNT) {
                    startProcessLocked(packageName, processName, userId, bpid, callingPid);
                }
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
        String authority = record.getProviderAuthority();
        Bundle init = ProviderCall.callSafely(authority, "_Black_|_init_process_", null, bundle);
        if (init == null) {
            // Diagnostic only: do not bypass OS provider visibility or permissions.
            boolean declared = false;
            try {
                ProviderInfo provider = BlackBoxCore.getContext().getPackageManager()
                        .resolveContentProvider(authority, 0);
                declared = provider != null
                        && BlackBoxCore.getHostPkg().equals(provider.packageName);
            } catch (RuntimeException e) {
                Log.w(TAG, "MC_PROVIDER_LOOKUP_FAILED", e);
            }
            Log.e(TAG, "MC_PROVIDER_NO_REPLY profile=" + record.userId
                    + " slot=" + record.bpid + " authority=" + authority
                    + " resolvesToHost=" + declared);
            return false;
        }
        IBinder appThread = BundleCompat.getBinder(init, "_Black_|_client_");
        if (appThread == null || !appThread.isBinderAlive()) {
            Log.e(TAG, "MC_PROVIDER_NO_CLIENT profile=" + record.userId + " slot=" + record.bpid);
            return false;
        }
        int clientPid = init.getInt("maxcloner.client_pid", -1);
        if (clientPid <= 0) {
            clientPid = getPid(BlackBoxCore.getContext(), ProxyManifest.getProcessName(record.bpid));
        }
        if (clientPid <= 0) {
            Log.e(TAG, "MC_PROVIDER_NO_PID profile=" + record.userId + " slot=" + record.bpid);
            return false;
        }
        record.pid = clientPid;
        if (!attachClientL(record, appThread)) return false;
        createProc(record);
        return true;
    }

    private boolean attachClientL(final ProcessRecord app, final IBinder appThread) {
        IBActivityThread activityThread = IBActivityThread.Stub.asInterface(appThread);
        if (activityThread == null) return false;
        IBinder.DeathRecipient recipient = () -> onProcessDie(app);
        try {
            appThread.linkToDeath(recipient, 0);
            app.appThread = ApplicationThreadCompat.asInterface(activityThread.getActivityThread());
            if (app.appThread == null || !appThread.isBinderAlive()) {
                appThread.unlinkToDeath(recipient, 0);
                return false;
            }
            app.bActivityThread = activityThread;
            return true;
        } catch (RemoteException | RuntimeException e) {
            try {
                appThread.unlinkToDeath(recipient, 0);
            } catch (RuntimeException ignored) {
                // Binder can already be dead.
            }
            Log.e(TAG, "MC_ATTACH_FAILED profile=" + app.userId + " slot=" + app.bpid, e);
            return false;
        }
    }

    private int fullUid(ProcessRecord record) {
        return BUserHandle.getUid(record.userId, record.buid);
    }

    public void onProcessDie(ProcessRecord record) {
        synchronized (mProcessLock) {
            int uid = fullUid(record);
            if (!mProcessMap.removeIfSame(uid, record.processName, record)) {
                // Late callback from a replaced/stopped process.
                return;
            }
            mPidsSelfLocked.remove(record);
            removeProc(record);
            Log.i(TAG, "MC_PROCESS_DIED profile=" + record.userId + " slot=" + record.bpid);
            if (mProcessMap.snapshot(uid).isEmpty()) {
                BNotificationManagerService.get()
                        .deletePackageNotification(record.getPackageName(), record.userId);
            }
        }
    }

    public ProcessRecord findProcessRecord(String packageName, String processName, int userId) {
        synchronized (mProcessLock) {
            int uid = BUserHandle.getUid(userId, BPackageManagerService.get().getAppId(packageName));
            return mProcessMap.get(uid, processName);
        }
    }

    public void killAllByPackageName(String packageName) {
        synchronized (mProcessLock) {
            List<ProcessRecord> snapshot = new ArrayList<>(mPidsSelfLocked);
            int appId = BPackageManagerService.get().getAppId(packageName);
            for (ProcessRecord record : snapshot) {
                if (BUserHandle.getAppId(record.buid) == appId) {
                    mProcessMap.removeIfSame(fullUid(record), record.processName, record);
                    mPidsSelfLocked.remove(record);
                    removeProc(record);
                    record.kill();
                    if (mProcessMap.snapshot(fullUid(record)).isEmpty()) {
                        BNotificationManagerService.get()
                                .deletePackageNotification(record.getPackageName(), record.userId);
                    }
                }
            }
        }
    }

    public void killPackageAsUser(String packageName, int userId) {
        synchronized (mProcessLock) {
            int uid = BUserHandle.getUid(userId, BPackageManagerService.get().getAppId(packageName));
            List<ProcessRecord> stopped = mProcessMap.removeAll(uid);
            for (ProcessRecord record : stopped) {
                mPidsSelfLocked.remove(record);
                removeProc(record);
                record.kill();
            }
            if (!stopped.isEmpty()) {
                BNotificationManagerService.get().deletePackageNotification(packageName, userId);
            }
        }
    }

    public List<ProcessRecord> getPackageProcessAsUser(String packageName, int userId) {
        synchronized (mProcessLock) {
            int uid = BUserHandle.getUid(userId, BPackageManagerService.get().getAppId(packageName));
            return mProcessMap.snapshot(uid);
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
        synchronized (mProcessLock) {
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
