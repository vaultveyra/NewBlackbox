package top.niunaijun.blackbox.core.system;

import android.content.pm.ApplicationInfo;
import android.accounts.AccountManager;
import android.os.Bundle;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import top.niunaijun.blackbox.core.system.accounts.AccountScope;
import top.niunaijun.blackbox.core.system.accounts.AccountScopeKey;
import top.niunaijun.blackbox.core.system.accounts.AccountScopeOptions;
import top.niunaijun.blackbox.core.system.accounts.AccountScopeResolver;
import top.niunaijun.blackbox.core.system.ProcessRecord;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class AccountScopeContractTest {
    private static ProcessCallerSnapshot snapshot(int pid, int uid,
                                                   String packageName, int userId) {
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = packageName;
        ProcessRecord record = new ProcessRecord(info, packageName);
        record.pid = pid;
        record.uid = uid;
        record.userId = userId;
        record.buid = 12000 + userId;
        java.util.List<ProcessRecord> records = new java.util.ArrayList<>();
        records.add(record);
        return ProcessCallerSnapshot.resolveFromLockedRegistry(pid, uid, records);
    }

    @Test
    public void durableKeyIsExactlyPackageAndVirtualUser() {
        AccountScopeKey alphaFive = new AccountScopeKey("com.example.alpha", 5);
        AccountScopeKey betaFive = new AccountScopeKey("com.example.beta", 5);
        AccountScopeKey alphaSix = new AccountScopeKey("com.example.alpha", 6);

        assertNotEquals(alphaFive, betaFive);
        assertNotEquals(alphaFive, alphaSix);
        assertEquals(new AccountScopeKey("com.example.alpha", 5), alphaFive);
        assertEquals("com.example.alpha#5", alphaFive.toString());
    }

    @Test
    public void operationAndProcessTokensDoNotChangeDurableOwnerKey() {
        ProcessCallerSnapshot firstProcess =
                snapshot(4201, 10042, "com.example.alpha", 5);
        ProcessCallerSnapshot secondProcess =
                snapshot(4202, 10042, "com.example.alpha", 5);

        AccountScope first = new AccountScope(firstProcess, 5, 1L);
        AccountScope second = new AccountScope(secondProcess, 5, 2L);

        assertEquals(first.key, second.key);
        assertNotEquals(first.operationId, second.operationId);
        assertFalse(first.hasSameProcessIncarnation(second));
        assertTrue(first.isSameDurableOwner(second));
    }

    @Test
    public void explicitUserMismatchFailsBeforeScopeCanBeCreated() {
        ProcessCallerSnapshot caller =
                snapshot(4203, 10042, "com.example.alpha", 5);
        try {
            new AccountScope(caller, 6, 3L);
            fail("cross-user request must be rejected");
        } catch (SecurityException expected) {
            // Expected.
        }
    }

    @Test
    public void missingSnapshotAndInvalidOperationIdAreRejected() {
        try {
            new AccountScope(null, 5, 1L);
            fail("missing ProcessCallerSnapshot must be rejected");
        } catch (SecurityException expected) {
            // Expected.
        }

        ProcessCallerSnapshot caller =
                snapshot(4204, 10042, "com.example.alpha", 5);
        try {
            new AccountScope(caller, 5, 0L);
            fail("operation ID must be positive");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    @Test
    public void inactiveUserAndUninstalledCallerCannotProduceAnAccountScope() {
        ProcessCallerSnapshot caller =
                snapshot(4206, 10042, "com.example.alpha", 5);
        try {
            AccountScopeResolver.createValidatedScope(
                    caller, 5, false, true, 6L);
            fail("deleting/inactive user must be rejected before account access");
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
    }

    @Test
    public void callerBundleCannotReplaceAuthenticatedPackageUidOrPid() {
        ProcessCallerSnapshot caller =
                snapshot(4207, 10042, "com.example.alpha", 5);
        AccountScope scope = new AccountScope(caller, 5, 8L);
        Bundle hostile = new Bundle();
        hostile.putString(AccountManager.KEY_ANDROID_PACKAGE_NAME, "com.example.beta");
        hostile.putInt(AccountManager.KEY_CALLER_UID, 99999);
        hostile.putInt(AccountManager.KEY_CALLER_PID, 99999);
        hostile.putString("synthetic.extra", "preserved");

        Bundle trusted = AccountScopeOptions.buildTrustedOptions(scope, hostile, true);
        assertEquals("com.example.alpha",
                trusted.getString(AccountManager.KEY_ANDROID_PACKAGE_NAME));
        assertEquals(10042, trusted.getInt(AccountManager.KEY_CALLER_UID));
        assertEquals(4207, trusted.getInt(AccountManager.KEY_CALLER_PID));
        assertEquals("preserved", trusted.getString("synthetic.extra"));
        assertTrue(trusted.getBoolean(
                top.niunaijun.blackbox.utils.compat.AccountManagerCompat.KEY_NOTIFY_ON_FAILURE));
    }

    @Test
    public void packageTargetAndCallerOwnerRemainDifferentValues() {
        ProcessCallerSnapshot caller =
                snapshot(4205, 10042, "com.example.owner", 8);
        AccountScope scope = new AccountScope(caller, 8, 5L);

        String targetPackage = "com.example.viewer";
        assertEquals("com.example.owner", scope.key.virtualPackageName);
        assertNotEquals(scope.key.virtualPackageName, targetPackage);
        assertEquals(8, scope.key.virtualUserId);
    }
}
