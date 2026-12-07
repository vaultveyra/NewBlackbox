package top.niunaijun.blackbox.core.system.accounts;

import android.accounts.AccountManager;
import android.os.Bundle;

/**
 * Builds authenticator options from untrusted caller input while replacing
 * identity fields with the immutable authenticated AccountScope.
 */
public final class AccountScopeOptions {
    private AccountScopeOptions() {
    }

    public static Bundle buildTrustedOptions(AccountScope scope, Bundle callerOptions,
                                             boolean notifyOnAuthFailure) {
        if (scope == null || scope.processSnapshot == null) {
            throw new SecurityException("Trusted AccountScope is required");
        }
        Bundle trusted = callerOptions == null ? new Bundle() : new Bundle(callerOptions);
        trusted.putString(AccountManager.KEY_ANDROID_PACKAGE_NAME,
                scope.key.virtualPackageName);
        trusted.putInt(AccountManager.KEY_CALLER_UID,
                scope.processSnapshot.callingUid);
        trusted.putInt(AccountManager.KEY_CALLER_PID,
                scope.processSnapshot.callingPid);
        if (notifyOnAuthFailure) {
            trusted.putBoolean(AccountManagerCompatKey.NOTIFY_ON_FAILURE, true);
        }
        return trusted;
    }

    /** Keeps this helper independent from package-private compatibility keys. */
    static final class AccountManagerCompatKey {
        static final String NOTIFY_ON_FAILURE =
                "android.accounts.AccountManagerCompat.KEY_NOTIFY_ON_FAILURE";
    }
}
