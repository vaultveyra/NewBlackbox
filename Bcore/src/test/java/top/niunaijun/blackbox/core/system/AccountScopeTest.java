package top.niunaijun.blackbox.core.system;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import top.niunaijun.blackbox.core.system.accounts.AccountScope;

import android.content.pm.ApplicationInfo;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class AccountScopeTest {
    private static ProcessRecord process(int pid, int uid, String packageName,
                                         int userId, int appId) {
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = packageName;
        ProcessRecord record = new ProcessRecord(info, packageName + ":remote");
        record.pid = pid;
        record.uid = uid;
        record.userId = userId;
        record.buid = appId;
        record.bpid = 1;
        return record;
    }

    private static ProcessCallerSnapshot snapshot(int pid, int userId) {
        List<ProcessRecord> records = new ArrayList<>();
        records.add(process(pid, 10042, "com.example.scope", userId, 12042));
        return ProcessCallerSnapshot.resolveFromLockedRegistry(pid, 10042, records);
    }

    @Test
    public void capturesOnlyTrustedPackageAndVirtualUserAndGeneratesMonotonicOperationIds() {
        ProcessCallerSnapshot snapshot = snapshot(4201, 6);
        assertNotNull(snapshot);

        AccountScope first = AccountScope.capture(snapshot, 6);
        AccountScope second = AccountScope.capture(snapshot, 6);

        assertEquals("com.example.scope", first.key.virtualPackageName);
        assertEquals(6, first.key.virtualUserId);
        assertSame(snapshot, first.processSnapshot);
        assertTrue(first.operationId > 0L);
        assertTrue(second.operationId > first.operationId);
        assertEquals(first.key, second.key);
    }

    @Test
    public void rejectsAidlUserIdMismatchInsteadOfCreatingAnotherScope() {
        ProcessCallerSnapshot snapshot = snapshot(4202, 6);
        assertNotNull(snapshot);
        try {
            AccountScope.capture(snapshot, 7);
            fail("caller-selected cross-user scope must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected fail-closed behavior.
        }
    }

    @Test
    public void rejectsMissingOrStructurallyInvalidProcessSnapshot() {
        try {
            AccountScope.capture(null, 0);
            fail("missing snapshot must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
        try {
            AccountScope.capture(snapshot(0, 0), 0);
            fail("invalid PID must not yield an account scope");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }
}
