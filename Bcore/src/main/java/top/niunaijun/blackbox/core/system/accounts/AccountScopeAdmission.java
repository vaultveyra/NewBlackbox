package top.niunaijun.blackbox.core.system.accounts;

import top.niunaijun.blackbox.core.system.user.BUserManagerService;

/**
 * Single admission wrapper for composite AccountManager operations and
 * asynchronous Session callbacks. The provider owns the real lifecycle gate;
 * operations are invoked only while its per-user in-flight lease is held.
 */
public final class AccountScopeAdmission {
    public interface Operation<T> {
        T run() throws Exception;
    }

    public interface LeaseProvider {
        <T> T withActiveUser(int userId, Operation<T> operation) throws Exception;
    }

    private static final LeaseProvider SYSTEM_PROVIDER = new LeaseProvider() {
        @Override
        public <T> T withActiveUser(int userId, Operation<T> operation) throws Exception {
            return BUserManagerService.get().withActiveUser(
                    userId,
                    new BUserManagerService.ActiveUserOperation<T>() {
                        @Override
                        public T run() throws Exception {
                            return operation.run();
                        }
                    });
        }
    };

    private AccountScopeAdmission() {
    }

    public static <T> T runWithSystemLease(AccountScope scope, Operation<T> operation)
            throws Exception {
        return runWithLease(scope, SYSTEM_PROVIDER, operation);
    }

    public static <T> T runWithLease(AccountScope scope, LeaseProvider provider,
                                     Operation<T> operation) throws Exception {
        if (scope == null || scope.key == null || provider == null || operation == null
                || scope.key.virtualUserId < 0) {
            throw new IllegalArgumentException("AccountScope, provider and operation are required");
        }
        return provider.withActiveUser(scope.key.virtualUserId, operation);
    }
}
