package top.niunaijun.blackbox.core.system.accounts;

import android.accounts.Account;

import java.util.List;

/** Pure synthetic-testable operations for composite-scoped account tokens. */
public final class AccountTokenOperations {
    private AccountTokenOperations() {
    }

    /**
     * Removes only persisted auth-token values of the requested account type.
     * User data is never inspected or changed.
     */
    public static boolean invalidatePersistentAuthTokens(BUserAccounts bucket,
                                                          String accountType,
                                                          String authToken,
                                                          List<Account> matchedAccounts) {
        if (bucket == null || accountType == null || authToken == null) {
            return false;
        }
        boolean removed = false;
        synchronized (bucket.lock) {
            for (BAccount entry : bucket.accounts) {
                if (entry != null && entry.account != null
                        && accountType.equals(entry.account.type)) {
                    if (matchedAccounts != null) {
                        matchedAccounts.add(entry.account);
                    }
                    removed |= entry.authTokens.values().remove(authToken);
                }
            }
        }
        return removed;
    }

    public static boolean matchesCacheInvalidation(TokenCache cache,
                                                    String targetPackage,
                                                    int targetUserId,
                                                    Account account,
                                                    String accountType,
                                                    String token) {
        return cache != null && cache.matchesTokenInvalidationScope(
                targetPackage, targetUserId, account, accountType, token);
    }
}
