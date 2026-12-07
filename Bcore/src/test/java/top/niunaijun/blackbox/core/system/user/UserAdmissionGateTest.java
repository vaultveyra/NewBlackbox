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
    public void closeAndDrainRejectsNewOperationsAndWaitsForExistingLease()
            throws Exception {
        BUserManagerService.UserAdmissionGate gate =
                new BUserManagerService.UserAdmissionGate();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            gate.enter();
            Future<Boolean> close = executor.submit(() -> gate.closeAndDrain(2000L));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            boolean closed = false;
            while (!closed && System.nanoTime() < deadline) {
                try {
                    gate.enter();
                    gate.leave();
                    Thread.sleep(2L);
                } catch (SecurityException expected) {
                    closed = true;
                }
            }
            assertTrue("deletion must close admission", closed);
            assertFalse("a pre-admitted operation must keep deletion waiting",
                    close.isDone());

            gate.leave();
            assertTrue(close.get(1, TimeUnit.SECONDS));
            try {
                gate.enter();
                fail("closed gate must reject new operations");
            } catch (SecurityException expected) {
                // expected
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void drainTimeoutLeavesAdmissionClosedUntilExplicitReopen()
            throws Exception {
        BUserManagerService.UserAdmissionGate gate =
                new BUserManagerService.UserAdmissionGate();
        gate.enter();
        assertFalse(gate.closeAndDrain(5L));

        try {
            gate.enter();
            fail("timed-out deletion must not reopen admission implicitly");
        } catch (SecurityException expected) {
            // expected
        }

        gate.reopen();
        gate.enter();
        gate.leave();
        gate.leave();
    }
}
