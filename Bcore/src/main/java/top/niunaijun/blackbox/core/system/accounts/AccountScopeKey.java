package top.niunaijun.blackbox.core.system.accounts;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Durable AccountManager owner key. Process incarnation is deliberately not
 * part of this key; it is an in-memory authorization token only.
 */
public final class AccountScopeKey implements Comparable<AccountScopeKey> {
    public final String virtualPackageName;
    public final int virtualUserId;

    public AccountScopeKey(String virtualPackageName, int virtualUserId) {
        if (virtualPackageName == null || virtualPackageName.isEmpty()
                || virtualPackageName.getBytes(StandardCharsets.UTF_8).length > 255
                || virtualPackageName.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException("Invalid virtual package name");
        }
        if (virtualUserId < 0) {
            throw new IllegalArgumentException("virtualUserId must be non-negative");
        }
        this.virtualPackageName = virtualPackageName;
        this.virtualUserId = virtualUserId;
    }

    @Override
    public int compareTo(AccountScopeKey other) {
        int packageOrder = virtualPackageName.compareTo(other.virtualPackageName);
        if (packageOrder != 0) {
            return packageOrder;
        }
        return Integer.compare(virtualUserId, other.virtualUserId);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof AccountScopeKey)) return false;
        AccountScopeKey that = (AccountScopeKey) other;
        return virtualUserId == that.virtualUserId
                && virtualPackageName.equals(that.virtualPackageName);
    }

    @Override
    public int hashCode() {
        return Objects.hash(virtualPackageName, virtualUserId);
    }

    @Override
    public String toString() {
        return virtualPackageName + "#" + virtualUserId;
    }
}
