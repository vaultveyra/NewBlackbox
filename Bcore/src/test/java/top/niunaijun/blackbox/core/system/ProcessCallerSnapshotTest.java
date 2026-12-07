package top.niunaijun.blackbox.core.system;

import android.content.pm.ApplicationInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ProcessCallerSnapshotTest {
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

    @Test
    public void capturesImmutableTrustedPidUidPackageAndUserTuple() {
        ProcessRecord record = process(4101, 10042, "com.example.alpha", 7, 12042);
        List<ProcessRecord> registry = new ArrayList<>();
        registry.add(record);

        ProcessCallerSnapshot snapshot =
                ProcessCallerSnapshot.resolveFromLockedRegistry(4101, 10042, registry);

        assertNotNull(snapshot);
        assertTrue(snapshot.isStructurallyValid());
        assertEquals(4101, snapshot.callingPid);
        assertEquals(10042, snapshot.callingUid);
        assertEquals(10042, snapshot.hostProcessUid);
        assertEquals("com.example.alpha", snapshot.packageName);
        assertEquals("com.example.alpha:remote", snapshot.processName);
        assertEquals(7, snapshot.virtualUserId);
        assertEquals(12042, snapshot.virtualAppId);
        assertEquals(record.processIncarnationId, snapshot.processIncarnationId);
        assertTrue(snapshot.matchesLiveRecord(4101, 10042, record));
    }

    @Test
    public void unknownPidAndBinderUidMismatchFailClosed() {
        List<ProcessRecord> registry = new ArrayList<>();
        registry.add(process(4102, 10042, "com.example.alpha", 7, 12042));

        assertNull(ProcessCallerSnapshot.resolveFromLockedRegistry(9999, 10042, registry));
        assertNull(ProcessCallerSnapshot.resolveFromLockedRegistry(4102, 10043, registry));
        assertNull(ProcessCallerSnapshot.resolveFromLockedRegistry(0, 10042, registry));
        assertNull(ProcessCallerSnapshot.resolveFromLockedRegistry(4102, -1, registry));
    }

    @Test
    public void duplicatePidEntriesFailClosedEvenWhenOneUidMatches() {
        List<ProcessRecord> registry = new ArrayList<>();
        registry.add(process(4103, 10042, "com.example.alpha", 7, 12042));
        registry.add(process(4103, 10042, "com.example.beta", 8, 12043));

        assertNull(ProcessCallerSnapshot.resolveFromLockedRegistry(4103, 10042, registry));
    }

    @Test
    public void processIncarnationChangesWhenPidIsReused() {
        ProcessRecord first = process(4104, 10042, "com.example.alpha", 7, 12042);
        ProcessRecord second = process(4104, 10042, "com.example.alpha", 7, 12042);
        assertNotEquals(first.processIncarnationId, second.processIncarnationId);

        List<ProcessRecord> registry = new ArrayList<>();
        registry.add(first);
        ProcessCallerSnapshot original =
                ProcessCallerSnapshot.resolveFromLockedRegistry(4104, 10042, registry);
        assertNotNull(original);

        registry.clear();
        registry.add(second);
        assertFalse(original.matchesLiveRecord(4104, 10042, second));

        ProcessCallerSnapshot current =
                ProcessCallerSnapshot.resolveFromLockedRegistry(4104, 10042, registry);
        assertNotNull(current);
        assertNotEquals(original.processIncarnationId, current.processIncarnationId);
    }

    @Test
    public void snapshotAndPidReuseMutationSerializeOnOneRegistryLock() throws Exception {
        final Object registryLock = new Object();
        final List<ProcessRecord> registry = new ArrayList<>();
        final ProcessRecord originalRecord =
                process(4105, 10042, "com.example.alpha", 7, 12042);
        registry.add(originalRecord);

        final CountDownLatch snapshotCaptured = new CountDownLatch(1);
        final CountDownLatch allowSnapshotToRelease = new CountDownLatch(1);
        final AtomicReference<ProcessCallerSnapshot> captured = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread snapshotThread = new Thread(() -> {
            try {
                synchronized (registryLock) {
                    ProcessCallerSnapshot snapshot =
                            ProcessCallerSnapshot.resolveFromLockedRegistry(
                                    4105, 10042, registry);
                    captured.set(snapshot);
                    snapshotCaptured.countDown();
                    if (!allowSnapshotToRelease.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("snapshot release barrier timed out");
                    }
                }
            } catch (Throwable t) {
                failure.set(t);
                snapshotCaptured.countDown();
            }
        }, "SyntheticPidSnapshot");

        Thread reuseThread = new Thread(() -> {
            try {
                if (!snapshotCaptured.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("snapshot capture barrier timed out");
                }
                synchronized (registryLock) {
                    registry.remove(originalRecord);
                    registry.add(process(4105, 10042,
                            "com.example.sibling", 8, 12043));
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "SyntheticPidReuse");

        snapshotThread.start();
        assertTrue(snapshotCaptured.await(5, TimeUnit.SECONDS));
        reuseThread.start();

        // The snapshot operation still owns registryLock. The simulated PID
        // reuse cannot mutate the registry until the immutable copy is done.
        allowSnapshotToRelease.countDown();
        snapshotThread.join(5000);
        reuseThread.join(5000);

        assertFalse(snapshotThread.isAlive());
        assertFalse(reuseThread.isAlive());
        if (failure.get() != null) {
            throw new AssertionError("synthetic PID race failed", failure.get());
        }

        ProcessCallerSnapshot originalSnapshot = captured.get();
        assertNotNull(originalSnapshot);
        synchronized (registryLock) {
            assertFalse(originalSnapshot.matchesLiveRecord(
                    4105, 10042, registry.get(0)));
            ProcessCallerSnapshot afterReuse =
                    ProcessCallerSnapshot.resolveFromLockedRegistry(
                            4105, 10042, registry);
            assertNotNull(afterReuse);
            assertEquals("com.example.sibling", afterReuse.packageName);
            assertEquals(8, afterReuse.virtualUserId);
            assertNotEquals(originalSnapshot.processIncarnationId,
                    afterReuse.processIncarnationId);
        }
    }
}
