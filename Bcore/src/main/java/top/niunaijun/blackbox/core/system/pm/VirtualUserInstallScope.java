package top.niunaijun.blackbox.core.system.pm;

import top.niunaijun.blackbox.core.system.user.BUserHandle;

/**
 * Distinguishes the package-manager USER_ALL selector from real virtual-user
 * identities. USER_ALL is valid only for the existing system-preinstall path.
 */
public final class VirtualUserInstallScope {
    private VirtualUserInstallScope() {
    }

    public static boolean isSystemSelector(int userId) {
        return userId == BUserHandle.USER_ALL;
    }

    public static boolean isValidInstallTarget(int userId) {
        return isSystemSelector(userId) || userId >= 0;
    }

    public static boolean requiresActiveVirtualUser(int userId) {
        return userId >= 0;
    }
}
