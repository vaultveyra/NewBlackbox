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
        if (requestedUserId != processSnapshot.virtualUserId) {
            throw new SecurityException(
                    "AccountManager requested user does not match authenticated caller scope");
        }
        if (!BUserManagerService.get().exists(processSnapshot.virtualUserId)) {
            throw new SecurityException("Virtual profile is not ACTIVE");
        }
        if (!BPackageManagerService.get().isInstalled(
                processSnapshot.packageName, processSnapshot.virtualUserId)) {
            throw new SecurityException(
                    "Caller package is not installed in its authenticated virtual profile");
        }

        long operationId = NEXT_OPERATION_ID.incrementAndGet();
        if (operationId <= 0L) {
            throw new IllegalStateException("AccountManager operation ID sequence exhausted");
        }
        return new AccountScope(processSnapshot, requestedUserId, operationId);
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
