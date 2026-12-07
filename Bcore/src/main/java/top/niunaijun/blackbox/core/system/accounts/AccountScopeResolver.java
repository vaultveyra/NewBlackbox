package top.niunaijun.blackbox.core.system.accounts;

import android.os.Binder;

import java.util.concurrent.atomic.AtomicLong;

import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.ProcessCallerSnapshot;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.core.system.user.BUserManagerService;

/**
 * The single entry-point resolver for ordinary virtual AccountManager calls.
 * Binder identity is captured exactly once and all other checks run after the
 * PID registry lock has been released by BProcessManagerService.
 */
public final class AccountScopeResolver {
    private static final AtomicLong NEXT_OPERATION_ID = new AtomicLong(0L);

    private AccountScopeResolver() {
    }

    public static AccountScope captureForVirtualCaller(int requestedUserId) {
        final int callingPid = Binder.getCallingPid();
        final int callingUid = Binder.getCallingUid();

        ProcessCallerSnapshot processSnapshot =
                BProcessManagerService.get().resolveCallerSnapshot(
                        callingPid, callingUid);
        if (processSnapshot == null) {
            throw new SecurityException(
                    "AccountManager caller PID/UID is not a trusted live virtual process");
        }
        long operationId = NEXT_OPERATION_ID.incrementAndGet();
        if (operationId <= 0L) {
            throw new IllegalStateException("AccountManager operation ID sequence exhausted");
        }
        return createValidatedScope(
                processSnapshot,
                requestedUserId,
                BUserManagerService.get().exists(processSnapshot.virtualUserId),
                BPackageManagerService.get().isInstalled(
                        processSnapshot.packageName, processSnapshot.virtualUserId),
                operationId);
    }

    /**
     * Pure validation seam shared by Binder entry and synthetic tests. A scope
     * is never returned for an inactive user or an uninstalled caller package.
     */
    static AccountScope createValidatedScope(ProcessCallerSnapshot snapshot,
                                             int requestedUserId,
                                             boolean userActive,
                                             boolean callerPackageInstalled,
                                             long operationId) {
        if (snapshot == null || !snapshot.isStructurallyValid()) {
            throw new SecurityException("No trusted caller snapshot");
        }
        if (requestedUserId != snapshot.virtualUserId) {
            throw new SecurityException(
                    "AccountManager requested user does not match authenticated caller scope");
        }
        if (!userActive) {
            throw new SecurityException("Virtual profile is not ACTIVE");
        }
        if (!callerPackageInstalled) {
            throw new SecurityException(
                    "Caller package is not installed in its authenticated virtual profile");
        }
        return new AccountScope(snapshot, requestedUserId, operationId);
    }

    public static boolean isCurrent(AccountScope scope) {
        if (scope == null) {
            return false;
        }
        if (!BUserManagerService.get().exists(scope.key.virtualUserId)) {
            return false;
        }
        if (!BPackageManagerService.get().isInstalled(
                scope.key.virtualPackageName, scope.key.virtualUserId)) {
            return false;
        }
        return BProcessManagerService.get().isProcessSnapshotCurrent(
                scope.processSnapshot);
    }
}
