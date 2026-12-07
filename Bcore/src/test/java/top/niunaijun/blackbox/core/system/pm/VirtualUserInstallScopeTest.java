package top.niunaijun.blackbox.core.system.pm;

import org.junit.Test;

import top.niunaijun.blackbox.core.system.user.BUserHandle;

import static org.junit.Assert.*;

public class VirtualUserInstallScopeTest {
    @Test
    public void userAllRemainsSystemSelectorNotVirtualProfile() {
        assertTrue(VirtualUserInstallScope.isSystemSelector(BUserHandle.USER_ALL));
        assertTrue(VirtualUserInstallScope.isValidInstallTarget(BUserHandle.USER_ALL));
        assertFalse(VirtualUserInstallScope.requiresActiveVirtualUser(BUserHandle.USER_ALL));
    }

    @Test
    public void nonNegativeIDsRequireAnActiveProfile() {
        for (int userId : new int[]{0, 1, 25, Integer.MAX_VALUE}) {
            assertFalse(VirtualUserInstallScope.isSystemSelector(userId));
            assertTrue(VirtualUserInstallScope.isValidInstallTarget(userId));
            assertTrue(VirtualUserInstallScope.requiresActiveVirtualUser(userId));
        }
    }

    @Test
    public void everyOtherNegativeIDIsRejected() {
        for (int userId : new int[]{-2, -3, -10000, Integer.MIN_VALUE}) {
            assertFalse(VirtualUserInstallScope.isSystemSelector(userId));
            assertFalse(VirtualUserInstallScope.isValidInstallTarget(userId));
            assertFalse(VirtualUserInstallScope.requiresActiveVirtualUser(userId));
        }
    }
}
