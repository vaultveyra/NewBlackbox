package top.niunaijun.blackbox.core.system;

import android.content.pm.ApplicationInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import top.niunaijun.blackbox.core.system.accounts.AccountScope;
import top.niunaijun.blackbox.core.system.accounts.AccountScopeAdmission;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class AccountScopeAdmissionTest {
    private static AccountScope scope(int userId) {
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = "com.example.alpha";
        ProcessRecord record = new ProcessRecord(info, info.packageName);
        record.pid = 7000 + userId;
        record.uid = 10042;
        record.userId = userId;
        record.buid = 12042;
        List<ProcessRecord> records = new ArrayList<>();
        records.add(record);
        ProcessCallerSnapshot snapshot = ProcessCallerSnapshot.resolveFromLockedRegistry(
                record.pid, record.uid, records);
        return new AccountScope(snapshot, userId, 100L + userId);
    }

    @Test
    public void callbackLeaseDrainsBeforeDeletionCanPassTheGate() throws Exception {
        FakeLeaseProvider provider = new FakeLeaseProvider();
        FakeGate target = provider.gate(5);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> callback = executor.submit(() ->
                    AccountScopeAdmission.runWithLease(scope(5), provider, () -> {
                        callbackEntered.countDown();
                        assertTrue(releaseCallback.await(2, TimeUnit.SECONDS));
                        return true;
                    }));
            assertTrue(callbackEntered.await(1, TimeUnit.SECONDS));

            Future<Boolean> deletionDrain =
                    executor.submit(() -> target.closeAndDrain(2000L));
            assertTrue(target.awaitClosed(1000L));
            assertFalse("deletion must wait for the in-flight callback",
                    deletionDrain.isDone());

            releaseCallback.countDown();
            assertTrue(callback.get(1, TimeUnit.SECONDS));
            assertTrue(deletionDrain.get(1, TimeUnit.SECONDS));
        } finally {
            releaseCallback.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void callbackAfterTargetClosureIsRejectedButSiblingUserIsAdmitted()
            throws Exception {
        FakeLeaseProvider provider = new FakeLeaseProvider();
        FakeGate target = provider.gate(5);
        AtomicInteger targetCalls = new AtomicInteger();
        AtomicInteger siblingCalls = new AtomicInteger();
        assertTrue(target.closeAndDrain(1000L));

        try {
            AccountScopeAdmission.runWithLease(scope(5), provider, () -> {
                targetCalls.incrementAndGet();
                return null;
            });
            fail("closed target user must reject callback work");
        } catch (SecurityException expected) {
            // Expected.
        }

        AccountScopeAdmission.runWithLease(scope(6), provider, () -> {
            siblingCalls.incrementAndGet();
            return null;
        });
        assertEquals(0, targetCalls.get());
        assertEquals(1, siblingCalls.get());
    }

    @Test
    public void providerReceivesTheImmutableScopeUserId() throws Exception {
        FakeLeaseProvider provider = new FakeLeaseProvider();
        AccountScopeAdmission.runWithLease(scope(12), provider, () -> "ok");
        assertEquals(12, provider.lastUserId);
    }

    @Test
    public void lazyBucketMaterializationDrainsAndCannotReappearAfterClosure()
            throws Exception {
        FakeLeaseProvider provider = new FakeLeaseProvider();
        FakeGate target = provider.gate(5);
        CountDownLatch lookupAdmitted = new CountDownLatch(1);
        CountDownLatch releaseLookup = new CountDownLatch(1);
        Map<Integer, String> scopedBuckets = new HashMap<>();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> inFlightLookup = executor.submit(() ->
                    AccountScopeAdmission.runWithLease(scope(5), provider, () -> {
                        lookupAdmitted.countDown();
                        assertTrue("release the already-admitted lookup",
                                releaseLookup.await(2, TimeUnit.SECONDS));
                        synchronized (scopedBuckets) {
                            String bucket = scopedBuckets.get(5);
                            if (bucket == null) {
                                bucket = "synthetic-user-5";
                                scopedBuckets.put(5, bucket);
                            }
                            return bucket;
                        }
                    }));
            assertTrue("target lookup must acquire its lease",
                    lookupAdmitted.await(1, TimeUnit.SECONDS));

            Future<Boolean> deletionDrain =
                    executor.submit(() -> target.closeAndDrain(2000L));
            assertTrue("target gate must close", target.awaitClosed(1000L));
            assertFalse("deletion must wait for the in-flight bucket lookup",
                    deletionDrain.isDone());

            releaseLookup.countDown();
            assertEquals("synthetic-user-5", inFlightLookup.get(1, TimeUnit.SECONDS));
            assertTrue("deletion drain completes after lookup leaves",
                    deletionDrain.get(1, TimeUnit.SECONDS));

            try {
                AccountScopeAdmission.runWithLease(scope(5), provider, () -> {
                    synchronized (scopedBuckets) {
                        scopedBuckets.put(5, "must-not-resurrect");
                    }
                    return null;
                });
                fail("post-close target lookup must be rejected before map mutation");
            } catch (SecurityException expected) {
                // Expected: target admission is closed.
            }

            AccountScopeAdmission.runWithLease(scope(6), provider, () -> {
                synchronized (scopedBuckets) {
                    scopedBuckets.put(6, "synthetic-user-6");
                }
                return null;
            });

            synchronized (scopedBuckets) {
                assertEquals("synthetic-user-5", scopedBuckets.get(5));
                assertEquals("synthetic-user-6", scopedBuckets.get(6));
                assertEquals("rejected target lookup must not change the map",
                        2, scopedBuckets.size());
            }
        } finally {
            releaseLookup.countDown();
            executor.shutdownNow();
        }
    }

    private static final class FakeLeaseProvider
            implements AccountScopeAdmission.LeaseProvider {
        private final Map<Integer, FakeGate> gates = new HashMap<>();
        volatile int lastUserId = -1;

        FakeGate gate(int userId) {
            synchronized (gates) {
                FakeGate gate = gates.get(userId);
                if (gate == null) {
                    gate = new FakeGate();
                    gates.put(userId, gate);
                }
                return gate;
            }
        }

        @Override
        public <T> T withActiveUser(int userId,
                                    AccountScopeAdmission.Operation<T> operation)
                throws Exception {
            lastUserId = userId;
            FakeGate gate = gate(userId);
            gate.enter();
            try {
                return operation.run();
            } finally {
                gate.leave();
            }
        }
    }

    private static final class FakeGate {
        private boolean accepting = true;
        private int inFlight;

        synchronized void enter() {
            if (!accepting) {
                throw new SecurityException("synthetic admission gate closed");
            }
            inFlight++;
        }

        synchronized void leave() {
            if (inFlight > 0) {
                inFlight--;
            }
            if (inFlight == 0) {
                notifyAll();
            }
        }

        synchronized boolean closeAndDrain(long timeoutMillis)
                throws InterruptedException {
            accepting = false;
            long deadline = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (inFlight > 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
            return true;
        }

        synchronized boolean awaitClosed(long timeoutMillis)
                throws InterruptedException {
            long deadline = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (accepting) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
            return true;
        }
    }
}
