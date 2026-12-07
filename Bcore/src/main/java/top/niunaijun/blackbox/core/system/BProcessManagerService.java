package top.niunaijun.blackbox.core.system;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
    private final Map<Integer, Map<String, ProcessRecord>> mProcessMap = new HashMap<>();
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
                        return app;
                    }
                }
                bpid = getUsingBPidL();
                Slog.d(TAG, "init bUid = " + buid + ", bPid = " + bpid);
            }
            if (bpid == -1) {
                throw new RuntimeException("No processes available");
            }
            app = new ProcessRecord(info, processName);
            app.uid = Process.myUid();
            app.bpid = bpid;
            app.buid = BPackageManagerService.get().getAppId(packageName);
            app.callingBUid = getBUidByPidOrPackageName(callingPid, packageName);
            app.userId = userId;

            bProcess.put(processName, app);
            synchronized (mPidsSelfLocked) {
                mPidsSelfLocked.add(app);
            }

            synchronized (mProcessMap) {
                mProcessMap.put(buid, bProcess);
            }
            if (!initAppProcessL(app)) {
                
                bProcess.remove(processName);
                synchronized (mPidsSelfLocked) {
                    mPidsSelfLocked.remove(app);
                }
                app = null;
            } else {
                int startedPid = getPid(
                        BlackBoxCore.getContext(),
                        ProxyManifest.getProcessName(app.bpid));
                synchronized (mPidsSelfLocked) {
                    app.pid = startedPid;
                }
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
            record.kill();
            Map<String, ProcessRecord> process = mProcessMap.get(record.buid);
            if (process != null) {
                process.remove(record.processName);
                if (process.isEmpty()) {
                    mProcessMap.remove(record.buid);
                }
            }
            synchronized (mPidsSelfLocked) {
                mPidsSelfLocked.remove(record);
            }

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
        // Resolve package metadata before entering the PID-registry lock.
        final int appId = BPackageManagerService.get().getAppId(packageName);
        synchronized (mProcessLock) {
            List<ProcessRecord> killed = new ArrayList<>();
            synchronized (mPidsSelfLocked) {
                for (ProcessRecord processRecord : mPidsSelfLocked) {
                    int processAppId = BUserHandle.getAppId(processRecord.buid);
                    if (appId == processAppId) {
                        killed.add(processRecord);
                    }
                }
                mPidsSelfLocked.removeAll(killed);
            }

            // Do process-map mutation and kill outside the PID lock.
            for (ProcessRecord processRecord : killed) {
                mProcessMap.remove(processRecord.buid);
                processRecord.kill();
            }
        }
    }

    public void killPackageAsUser(String packageName, int userId) {
        final int appId = BPackageManagerService.get().getAppId(packageName);
        final int buid = BUserHandle.getUid(userId, appId);
        synchronized (mProcessLock) {
            Map<String, ProcessRecord> process = mProcessMap.get(buid);
            if (process == null) {
                return;
            }
            List<ProcessRecord> stopped = new ArrayList<>(process.values());
            synchronized (mPidsSelfLocked) {
                mPidsSelfLocked.removeAll(stopped);
            }
            mProcessMap.remove(buid);
            for (ProcessRecord value : stopped) {
                value.kill();
            }
        }
    }

    /**
     * Removes every ProcessRecord owned by one virtual user, requests process
     * termination outside registry locks, and verifies that the corresponding
     * host PIDs have exited. A missing process-list readback fails closed.
     */
    public boolean killUserProcessesAndWait(int userId, long timeoutMillis) {
        if (userId < 0 || timeoutMillis <= 0L) {
            return false;
        }
        final List<ProcessRecord> stopped = new ArrayList<>();
        synchronized (mProcessLock) {
            synchronized (mPidsSelfLocked) {
                for (ProcessRecord record : mPidsSelfLocked) {
                    if (record != null && record.userId == userId) {
                        stopped.add(record);
                    }
                }
                mPidsSelfLocked.removeAll(stopped);
            }
            synchronized (mProcessMap) {
                List<Integer> emptyKeys = new ArrayList<>();
                for (Map.Entry<Integer, Map<String, ProcessRecord>> entry
                        : mProcessMap.entrySet()) {
                    Map<String, ProcessRecord> processes = entry.getValue();
                    if (processes == null) {
                        emptyKeys.add(entry.getKey());
                        continue;
                    }
                    processes.values().removeIf(record ->
                            record != null && record.userId == userId);
                    if (processes.isEmpty()) {
                        emptyKeys.add(entry.getKey());
                    }
                }
                for (Integer key : emptyKeys) {
                    mProcessMap.remove(key);
                }
            }
        }

        for (ProcessRecord record : stopped) {
            record.kill();
        }

        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (true) {
            boolean anyRunning = false;
            ActivityManager manager = (ActivityManager) BlackBoxCore.getContext()
                    .getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) {
                return false;
            }
            List<ActivityManager.RunningAppProcessInfo> running =
                    manager.getRunningAppProcesses();
            if (running == null) {
                return false;
            }
            for (ProcessRecord record : stopped) {
                if (record.pid <= 0) {
                    return false;
                }
                for (ActivityManager.RunningAppProcessInfo process : running) {
                    if (process != null && process.pid == record.pid) {
                        anyRunning = true;
                        break;
                    }
                }
                if (anyRunning) {
                    break;
                }
            }
            if (!anyRunning) {
                return true;
            }
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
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

    /**
     * Captures a trusted Binder caller identity. The returned object is a
     * defensive immutable copy and never exposes a mutable ProcessRecord.
     */
    public ProcessCallerSnapshot resolveCallerSnapshot(int callingPid, int callingUid) {
        synchronized (mPidsSelfLocked) {
            return ProcessCallerSnapshot.resolveFromLockedRegistry(
                    callingPid, callingUid, mPidsSelfLocked);
        }
    }

    /**
     * Revalidates a captured process incarnation. No Binder, PackageManager,
     * process-map or other lock is acquired while holding the PID lock.
     */
    public boolean isProcessSnapshotCurrent(ProcessCallerSnapshot snapshot) {
        if (snapshot == null || !snapshot.isStructurallyValid()) {
            return false;
        }
        synchronized (mPidsSelfLocked) {
            ProcessRecord matched = null;
            int matches = 0;
            for (ProcessRecord record : mPidsSelfLocked) {
                if (record != null && record.pid == snapshot.callingPid) {
                    matched = record;
                    matches++;
                    if (matches > 1) {
                        return false;
                    }
                }
            }
            return matches == 1 && snapshot.matchesLiveRecord(
                    snapshot.callingPid, snapshot.callingUid, matched);
        }
    }

    /**
     * Compatibility lookup for non-authorization callers only. Authorization
     * code must use resolveCallerSnapshot() instead of retaining this mutable
     * ProcessRecord after the method releases the registry lock.
     */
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
