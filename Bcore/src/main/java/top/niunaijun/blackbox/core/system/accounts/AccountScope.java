package top.niunaijun.blackbox.core.system.accounts;

import top.niunaijun.blackbox.core.system.ProcessCallerSnapshot;

/**
 * Immutable caller authorization context captured at Binder entry.
 */
public final class AccountScope {
    public final AccountScopeKey key;
    public final ProcessCallerSnapshot processSnapshot;
    public final long operationId;

    public AccountScope(ProcessCallerSnapshot processSnapshot,
                        int requestedVirtualUserId, long operationId) {
        if (processSnapshot == null || !processSnapshot.isStructurallyValid()) {
            throw new SecurityException("No trusted ProcessCallerSnapshot");
        }
        if (requestedVirtualUserId != processSnapshot.virtualUserId) {
            throw new SecurityException("AccountManager userId does not match the caller profile");
        }
        if (operationId <= 0L) {
            throw new IllegalArgumentException("operationId must be positive");
        }
        this.key = new AccountScopeKey(
                processSnapshot.packageName, processSnapshot.virtualUserId);
        this.processSnapshot = processSnapshot;
        this.operationId = operationId;
    }

    public String getVirtualPackageName() {
        return key.virtualPackageName;
    }

    public int getVirtualUserId() {
        return key.virtualUserId;
    }

    public boolean isSameDurableOwner(AccountScope other) {
        return other != null && key.equals(other.key);
    }

    public boolean hasSameProcessIncarnation(AccountScope other) {
        return other != null
                && key.equals(other.key)
                && processSnapshot.processIncarnationId
                == other.processSnapshot.processIncarnationId;
    }
}
