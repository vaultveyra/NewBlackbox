package top.niunaijun.blackbox.core.system;

import android.text.TextUtils;

import java.util.List;

/**
 * Immutable caller identity copied from one live ProcessRecord while the
 * PID registry lock is held. Never retains the mutable ProcessRecord itself.
 */
public final class ProcessCallerSnapshot {
    public final int callingPid;
    public final int callingUid;
    public final int hostProcessUid;
    public final String packageName;
    public final String processName;
    public final int virtualUserId;
    public final int virtualAppId;
    public final long processIncarnationId;

    private ProcessCallerSnapshot(int callingPid, int callingUid,
                                  int hostProcessUid, String packageName,
                                  String processName, int virtualUserId,
                                  int virtualAppId, long processIncarnationId) {
        this.callingPid = callingPid;
        this.callingUid = callingUid;
        this.hostProcessUid = hostProcessUid;
        this.packageName = packageName;
        this.processName = processName;
        this.virtualUserId = virtualUserId;
        this.virtualAppId = virtualAppId;
        this.processIncarnationId = processIncarnationId;
    }

    /**
     * Resolve against a PID-registry collection while the caller holds the
     * registry's single lock. Returns null for a missing/duplicate/stale PID,
     * caller UID mismatch, or an incomplete process record.
     *
     * This method performs no Binder, PackageManager, I/O or lock acquisition.
     */
    static ProcessCallerSnapshot resolveFromLockedRegistry(
            int callingPid, int callingUid, List<ProcessRecord> records) {
        if (callingPid <= 0 || callingUid < 0 || records == null) {
            return null;
        }

        ProcessRecord matched = null;
        int matches = 0;
        for (ProcessRecord record : records) {
            if (record != null && record.pid == callingPid) {
                matched = record;
                matches++;
                if (matches > 1) {
                    return null;
                }
            }
        }

        if (matches != 1 || matched == null || matched.uid != callingUid
                || matched.pid != callingPid || matched.userId < 0
                || matched.buid < 0 || matched.processIncarnationId <= 0L
                || matched.info == null
                || TextUtils.isEmpty(matched.info.packageName)
                || TextUtils.isEmpty(matched.processName)) {
            return null;
        }

        return new ProcessCallerSnapshot(
                callingPid,
                callingUid,
                matched.uid,
                matched.info.packageName,
                matched.processName,
                matched.userId,
                matched.buid,
                matched.processIncarnationId);
    }

    /**
     * Validates a newly captured snapshot against the exact live record.
     * Caller must hold the PID-registry lock while invoking this method.
     */
    boolean matchesLiveRecord(int callingPid, int callingUid,
                              ProcessRecord record) {
        return record != null
                && callingPid == this.callingPid
                && callingUid == this.callingUid
                && record.pid == this.callingPid
                && record.uid == this.hostProcessUid
                && record.uid == this.callingUid
                && record.userId == this.virtualUserId
                && record.buid == this.virtualAppId
                && record.processIncarnationId == this.processIncarnationId
                && record.info != null
                && this.packageName.equals(record.info.packageName)
                && this.processName.equals(record.processName);
    }

    public boolean isStructurallyValid() {
        return callingPid > 0
                && callingUid >= 0
                && hostProcessUid == callingUid
                && virtualUserId >= 0
                && virtualAppId >= 0
                && processIncarnationId > 0L
                && !TextUtils.isEmpty(packageName)
                && !TextUtils.isEmpty(processName);
    }

    @Override
    public String toString() {
        return "ProcessCallerSnapshot{"
                + "pid=" + callingPid
                + ", uid=" + callingUid
                + ", packageName='" + packageName + '\''
                + ", processName='" + processName + '\''
                + ", virtualUserId=" + virtualUserId
                + ", virtualAppId=" + virtualAppId
                + ", processIncarnationId=" + processIncarnationId
                + '}';
    }
}
