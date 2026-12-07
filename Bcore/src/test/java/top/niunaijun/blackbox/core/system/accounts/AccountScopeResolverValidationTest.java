package top.niunaijun.blackbox.core.system.accounts;

import android.accounts.AccountManager;
import android.os.Bundle;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import top.niunaijun.blackbox.core.system.ProcessCallerSnapshot;
import top.niunaijun.blackbox.utils.compat.AccountManagerCompat;

import java.lang.reflect.Constructor;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class AccountScopeResolverValidationTest {
    private static ProcessCallerSnapshot snapshot(int pid, int uid,
                                                  String packageName, int userId)
            throws Exception {
        Constructor<ProcessCallerSnapshot> constructor =
                ProcessCallerSnapshot.class.getDeclaredConstructor(
                        int.class, int.class, int.class, String.class, String.class,
                        int.class, int.class, long.class);
        constructor.setAccessible(true);
        return constructor.newInstance(
                pid, uid, uid, packageName, packageName + ":remote",
                userId, 12000 + userId, 99L + userId);
    }

    @Test
    public void inactiveUserAndUninstalledCallerCannotProduceAnAccountScope()
            throws Exception {
        ProcessCallerSnapshot caller =
                snapshot(8201, 10042, "com.example.alpha", 5);
        try {
            AccountScopeResolver.createValidatedScope(
                    caller, 5, false, true, 6L);
            fail("inactive/deleting user must be rejected");
        } catch (SecurityException expected) {
            // Expected.
        }
        try {
            AccountScopeResolver.createValidatedScope(
                    caller, 5, true, false, 7L);
            fail("uninstalled caller package must be rejected");
        } catch (SecurityException expected) {
            // Expected.
        }
        try {
            AccountScopeResolver.createValidatedScope(
                    caller, 6, true, true, 8L);
            fail("requested user mismatch must be rejected");
        } catch (SecurityException expected) {
            // Expected.
        }
    }

    @Test
    public void callerBundleCannotReplaceAuthenticatedPackageUidOrPid()
            throws Exception {
        ProcessCallerSnapshot caller =
                snapshot(8202, 10042, "com.example.alpha", 5);
        AccountScope scope = new AccountScope(caller, 5, 9L);
        Bundle hostile = new Bundle();
        hostile.putString(AccountManager.KEY_ANDROID_PACKAGE_NAME, "com.example.beta");
        hostile.putInt(AccountManager.KEY_CALLER_UID, 99999);
        hostile.putInt(AccountManager.KEY_CALLER_PID, 99999);
        hostile.putString("synthetic.extra", "preserved");

        Bundle trusted = AccountScopeOptions.buildTrustedOptions(scope, hostile, true);
        assertEquals("com.example.alpha",
                trusted.getString(AccountManager.KEY_ANDROID_PACKAGE_NAME));
        assertEquals(10042, trusted.getInt(AccountManager.KEY_CALLER_UID));
        assertEquals(8202, trusted.getInt(AccountManager.KEY_CALLER_PID));
        assertEquals("preserved", trusted.getString("synthetic.extra"));
        assertTrue(trusted.getBoolean(AccountManagerCompat.KEY_NOTIFY_ON_FAILURE));
    }
}
