package top.niunaijun.blackbox.core.system.user;

import org.junit.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class UserAdmissionGateTest {
    @Test
    public void reentrantOperationCanAcquireLeaseWhileOuterOperationIsActive()
            throws Exception {
        BUserManagerService.UserAdmissionGate gate =
                new BUserManagerService.UserAdmissionGate();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            gate.enter();
            Future<Boolean> nested = executor.submit(() -> {
                gate.enter();
                gate.leave();
                return true;
            });
            assertTrue(nested.get(500, TimeUnit.MILLISECONDS));
            gate.leave();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void ownerThreadMayFinishNestedLeaseAfterCloseButFreshThreadIsRejected()
            throws Exception {
        BUserManagerService.UserAdmissionGate gate =
                new BUserManagerService.UserAdmissionGate();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            gate.enter();
            Future<Boolean> close = executor.submit(() -> gate.closeAndDrain(2000L));
            Future<Boolean> freshThreadRejected = executor.submit(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                while (System.nanoTime() < deadline) {
                    try {
                        gate.enter();
                        gate.leave();
                        Thread.sleep(2L);
                    } catch (SecurityException expected) {
                        return true;
                    }
                }
                return false;
            });

            assertTrue("new thread must observe closed admission",
                    freshThreadRejected.get(1200, TimeUnit.MILLISECONDS));
            assertFalse("deletion must still wait for the outer owner lease",
                    close.isDone());

            gate.enter();
            gate.leave();
            assertFalse(close.isDone());

            gate.leave();
            assertTrue(close.get(1, TimeUnit.SECONDS));
            try {
                gate.enter();
                fail("fully drained closed gate must reject a new lease");
            } catch (SecurityException expected) {
                // Expected.
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void drainTimeoutAllowsOnlyOwnerNestedLeaseUntilExplicitReopen()
            throws Exception {
        BUserManagerService.UserAdmissionGate gate =
                new BUserManagerService.UserAdmissionGate();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            gate.enter();
            assertFalse(gate.closeAndDrain(5L));

            Future<Boolean> freshThreadRejected = executor.submit(() -> {
                try {
                    gate.enter();
                    gate.leave();
                    return false;
                } catch (SecurityException expected) {
                    return true;
                }
            });
            assertTrue(freshThreadRejected.get(1, TimeUnit.SECONDS));

            gate.enter();
            gate.leave();
            gate.leave();

            gate.reopen();
            Future<Boolean> admittedAfterReopen = executor.submit(() -> {
                gate.enter();
                gate.leave();
                return true;
            });
            assertTrue(admittedAfterReopen.get(1, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void unmatchedLeaveCannotReleaseAnotherThreadsLease() throws Exception {
        BUserManagerService.UserAdmissionGate gate =
                new BUserManagerService.UserAdmissionGate();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            gate.enter();
            Future<Boolean> rejected = executor.submit(() -> {
                try {
                    gate.leave();
                    return false;
                } catch (IllegalStateException expected) {
                    return true;
                }
            });
            assertTrue(rejected.get(1, TimeUnit.SECONDS));

            assertFalse("unmatched leave must not decrement another thread's count",
                    gate.closeAndDrain(5L));
            gate.leave();
            gate.reopen();
            assertTrue(gate.closeAndDrain(1000L));
        } finally {
            executor.shutdownNow();
        }
    }
}
