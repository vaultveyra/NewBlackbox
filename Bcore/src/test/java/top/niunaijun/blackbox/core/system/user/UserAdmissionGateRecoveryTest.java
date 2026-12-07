package top.niunaijun.blackbox.core.system.user;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class UserAdmissionGateRecoveryTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void failedInitialJournalCommitReopensOnlyExactDurablyActiveGate()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        UserRegistryStore registry = createRegistry("initial-journal-failure.bin",
                storage, Arrays.asList(10, 11));
        byte[] before = storage.snapshot();

        BUserManagerService.UserAdmissionGate target =
                new BUserManagerService.UserAdmissionGate();
        BUserManagerService.UserAdmissionGate sibling =
                new BUserManagerService.UserAdmissionGate();
        assertTrue(target.closeAndDrain(1000L));
        assertTrue(sibling.closeAndDrain(1000L));

        // The first write after setup is ACTIVE -> DELETING. The fake AtomicFile
        // storage preserves the previous durable bytes when that write fails.
        storage.failAtWrite = storage.writeCount + 1;
        BUserDeletionCoordinator coordinator = createCoordinator(registry);
        try {
            coordinator.deleteUser(10);
            fail("expected initial deletion journal persistence failure");
        } catch (IOException expected) {
            assertTrue(BUserManagerService.reopenAdmissionIfDurablyActive(
                    target, registry, 10));
        }

        target.enter();
        target.leave();
        assertGateClosed(sibling);
        assertArrayEquals("failed atomic commit must preserve registry bytes",
                before, storage.snapshot());
        assertTrue(registry.isUserActiveFromStorage(10));
        assertTrue(registry.isUserActiveFromStorage(11));
    }

    @Test
    public void failureAfterDeletingIsDurableKeepsAdmissionClosed()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        UserRegistryStore registry = createRegistry("progress-write-failure.bin",
                storage, Collections.singletonList(20));

        BUserManagerService.UserAdmissionGate gate =
                new BUserManagerService.UserAdmissionGate();
        assertTrue(gate.closeAndDrain(1000L));

        // beginDeletion is the first write and succeeds. The subsequent
        // progress commit fails after DELETING is already durable.
        storage.failAtWrite = storage.writeCount + 2;
        try {
            createCoordinator(registry).deleteUser(20);
            fail("expected deletion progress persistence failure");
        } catch (IOException expected) {
            assertFalse(BUserManagerService.reopenAdmissionIfDurablyActive(
                    gate, registry, 20));
        }

        assertFalse(registry.isUserActiveFromStorage(20));
        assertGateClosed(gate);
    }

    @Test
    public void unreadableDurableRegistryKeepsAdmissionClosed()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        UserRegistryStore registry = createRegistry("readback-failure.bin",
                storage, Collections.singletonList(30));

        BUserManagerService.UserAdmissionGate gate =
                new BUserManagerService.UserAdmissionGate();
        assertTrue(gate.closeAndDrain(1000L));

        storage.failAtWrite = storage.writeCount + 1;
        try {
            createCoordinator(registry).deleteUser(30);
            fail("expected initial deletion journal persistence failure");
        } catch (IOException expected) {
            storage.failNextRead = true;
            assertFalse(BUserManagerService.reopenAdmissionIfDurablyActive(
                    gate, registry, 30));
        }

        assertGateClosed(gate);
    }

    private UserRegistryStore createRegistry(String fileName, MemoryStorage storage,
                                             List<Integer> activeUsers) throws Exception {
        UserRegistryStore registry = new UserRegistryStore(
                new File(temporaryFolder.getRoot(), fileName), storage);
        registry.loadOrMigrate(activeUsers, Collections.<Integer>emptyList());
        return registry;
    }

    private static BUserDeletionCoordinator createCoordinator(
            final UserRegistryStore registry) {
        return new BUserDeletionCoordinator(new BUserDeletionCoordinator.Journal() {
            @Override
            public UserRegistryStore.DeletionOperation beginDeletion(int userId)
                    throws IOException {
                return registry.beginDeletion(userId);
            }

            @Override
            public boolean updateProgress(int userId, long operationId, int completedStage)
                    throws IOException {
                return registry.updateDeletionProgress(userId, operationId, completedStage);
            }

            @Override
            public boolean markRetryable(int userId, long operationId, int completedStage,
                                         String errorCode, List<String> failedComponents)
                    throws IOException {
                return registry.markDeletionRetryable(userId, operationId, completedStage,
                        errorCode, failedComponents);
            }

            @Override
            public boolean markDeleted(int userId, long operationId) throws IOException {
                return registry.markDeletedAfterVerification(userId, operationId);
            }
        }, new BUserDeletionCoordinator.StageExecutor() {
            @Override
            public String executeStage(int userId, long operationId, int stage) {
                return null;
            }

            @Override
            public boolean verifyDeletion(int userId, long operationId) {
                return true;
            }
        });
    }

    private static void assertGateClosed(
            BUserManagerService.UserAdmissionGate gate) {
        try {
            gate.enter();
            gate.leave();
            fail("admission must remain closed");
        } catch (SecurityException expected) {
            // expected
        }
    }

    private static final class MemoryStorage implements UserRegistryStore.Storage {
        private byte[] bytes;
        private int writeCount;
        private int failAtWrite = -1;
        private boolean failNextRead;

        @Override
        public byte[] read(File file) throws IOException {
            if (failNextRead) {
                failNextRead = false;
                throw new IOException("injected registry readback failure");
            }
            return snapshot();
        }

        @Override
        public void writeAtomically(File file, byte[] value) throws IOException {
            writeCount++;
            if (writeCount == failAtWrite) {
                throw new IOException("injected atomic registry write failure");
            }
            bytes = value.clone();
        }

        byte[] snapshot() {
            return bytes == null ? null : bytes.clone();
        }
    }
}
