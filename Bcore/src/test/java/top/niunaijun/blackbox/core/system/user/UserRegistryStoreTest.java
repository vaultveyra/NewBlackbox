package top.niunaijun.blackbox.core.system.user;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class UserRegistryStoreTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private File registryFile(String name) {
        return new File(temporaryFolder.getRoot(), name);
    }

    @Test
    public void migrationSeedsHighWaterAndOnlyPromotesVerifiedLegacyUsers() throws Exception {
        File file = registryFile("registry-migration.bin");
        UserRegistryStore store = new UserRegistryStore(file);
        store.loadOrMigrate(Arrays.asList(0, 3, 7), Arrays.asList(2, 9));

        assertEquals(9, store.getHighWaterUserId());
        assertTrue(store.isUserActive(0));
        assertTrue(store.isUserActive(3));
        assertTrue(store.isUserActive(7));
        assertFalse(store.isUserActive(2));
        assertFalse(store.isUserActive(9));
        assertEquals(UserRegistryStore.ADMISSION_REJECTED,
                store.reserveExplicitUserId(8));
        assertEquals(10, store.reserveNextUserId());

        UserRegistryStore restarted = new UserRegistryStore(file);
        restarted.loadOrMigrate(Arrays.asList(0, 3, 7, 11),
                Arrays.asList(2, 9, 15));
        // The preexisting high-water mark protects the reserved ID 10.
        // Newly observed user.conf ID 11 is reconciled as ACTIVE, while
        // directory-only ID 15 is retired without being exposed as a user.
        assertTrue(restarted.isUserActive(11));
        assertFalse(restarted.isUserActive(15));
        assertEquals(15, restarted.getHighWaterUserId());
    }

    @Test
    public void existingRegistryReconcilesLaterLegacyUsersAndDirectoryEvidence() throws Exception {
        File file = registryFile("registry-later-legacy-evidence.bin");
        UserRegistryStore initial = new UserRegistryStore(file);
        initial.loadOrMigrate(Arrays.asList(0, 3),
                Arrays.asList(1, 5));
        assertEquals(5, initial.getHighWaterUserId());

        // Simulate a legacy app build creating user 8 after the registry
        // was first installed. User.conf proves ACTIVE; directory-only ID 11
        // must be retired but must not be exposed as ACTIVE.
        UserRegistryStore afterLegacyBuild = new UserRegistryStore(file);
        afterLegacyBuild.loadOrMigrate(Arrays.asList(0, 3, 15, 8),
                Arrays.asList(1, 5, 20));
        assertTrue(afterLegacyBuild.isUserActive(8));
        assertTrue(afterLegacyBuild.isUserActive(15));
        assertFalse(afterLegacyBuild.isUserActive(20));
        assertEquals(20, afterLegacyBuild.getHighWaterUserId());
        assertEquals(21, afterLegacyBuild.reserveNextUserId());

        // A missing low ID below high-water is not reopened from old evidence.
        UserRegistryStore later = new UserRegistryStore(file);
        later.loadOrMigrate(Arrays.asList(0, 3, 8, 15, 14),
                Collections.<Integer>emptyList());
        assertFalse(later.isUserActive(14));
        assertEquals(21, later.getHighWaterUserId());
        assertEquals(22, later.reserveNextUserId());
    }

    @Test
    public void allocatorIsMonotonicAcrossRegistryReload() throws Exception {
        File file = registryFile("registry-reload.bin");
        UserRegistryStore first = new UserRegistryStore(file);
        first.loadOrMigrate(Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList());
        assertEquals(0, first.reserveNextUserId());
        assertEquals(1, first.reserveNextUserId());

        UserRegistryStore afterRestart = new UserRegistryStore(file);
        afterRestart.loadOrMigrate(Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList());
        assertEquals(1, afterRestart.getHighWaterUserId());
        assertEquals(2, afterRestart.reserveNextUserId());
    }

    @Test
    public void explicitAdmissionCannotFillConsumedGapOrReuseId() throws Exception {
        UserRegistryStore store = new UserRegistryStore(registryFile("registry-explicit.bin"));
        store.loadOrMigrate(Arrays.asList(0, 4), Collections.<Integer>emptyList());

        assertEquals(UserRegistryStore.ADMISSION_REJECTED,
                store.reserveExplicitUserId(2));
        assertEquals(UserRegistryStore.ADMISSION_RESERVED,
                store.reserveExplicitUserId(5));
        assertTrue(store.markUserActive(5));
        assertEquals(UserRegistryStore.ADMISSION_ALREADY_ACTIVE,
                store.reserveExplicitUserId(5));
        for (int invalidId : new int[]{-1, -2, Integer.MIN_VALUE}) {
            assertEquals(UserRegistryStore.ADMISSION_REJECTED,
                    store.reserveExplicitUserId(invalidId));
        }
        assertEquals(5, store.getHighWaterUserId());
    }

    @Test
    public void provisioningIsPromotedOnlyWhenExactLegacyRecordExists() throws Exception {
        File file = registryFile("registry-provisioning.bin");
        UserRegistryStore first = new UserRegistryStore(file);
        first.loadOrMigrate(Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList());
        assertEquals(UserRegistryStore.ADMISSION_RESERVED,
                first.reserveExplicitUserId(6));

        UserRegistryStore restarted = new UserRegistryStore(file);
        restarted.loadOrMigrate(Arrays.asList(6), Collections.<Integer>emptyList());
        assertTrue(restarted.isUserActive(6));
        assertEquals(UserRegistryStore.ADMISSION_ALREADY_ACTIVE,
                restarted.reserveExplicitUserId(6));
    }

    @Test
    public void failedAtomicCommitDoesNotReturnOrConsumeAnId() throws Exception {
        FaultStorage storage = new FaultStorage();
        UserRegistryStore store = new UserRegistryStore(
                registryFile("registry-fault.bin"), storage);
        store.loadOrMigrate(Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList());

        storage.failNextWrite = true;
        try {
            store.reserveNextUserId();
            fail("expected persistence failure");
        } catch (IOException expected) {
            // Expected: reservation must not be exposed as successful.
        }
        assertEquals(-1, store.getHighWaterUserId());
        assertNull(store.getRecord(0));
        assertEquals(0, store.reserveNextUserId());
    }

    @Test
    public void checksumCorruptionFailsClosedInsteadOfReseeding() throws Exception {
        File file = registryFile("registry-corrupt.bin");
        UserRegistryStore store = new UserRegistryStore(file);
        store.loadOrMigrate(Arrays.asList(0, 5), Collections.<Integer>emptyList());

        byte[] bytes = readFile(file);
        bytes[bytes.length - 1] ^= 0x01;
        writeFile(file, bytes);

        UserRegistryStore restarted = new UserRegistryStore(file);
        try {
            restarted.loadOrMigrate(Arrays.asList(0, 5, 12),
                    Collections.<Integer>emptyList());
            fail("corrupt registry must not be reset or reseeded");
        } catch (IOException expected) {
            // Expected fail-closed behavior.
        }
    }

    @Test
    public void unknownSchemaVersionFailsClosed() throws Exception {
        File file = registryFile("registry-version.bin");
        UserRegistryStore store = new UserRegistryStore(file);
        store.loadOrMigrate(Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList());

        byte[] bytes = readFile(file);
        bytes[7] = 2; // The low byte of the schema-version integer.
        writeFile(file, bytes);

        try {
            new UserRegistryStore(file).loadOrMigrate(
                    Collections.<Integer>emptyList(),
                    Collections.<Integer>emptyList());
            fail("unknown schema version must be rejected");
        } catch (IOException expected) {
            // Expected fail-closed behavior.
        }
    }

    @Test
    public void deletionJournalIsIdempotentAndRequiresVerifiedStage() throws Exception {
        File file = registryFile("registry-deletion.bin");
        UserRegistryStore store = new UserRegistryStore(file);
        store.loadOrMigrate(Arrays.asList(4), Collections.<Integer>emptyList());

        UserRegistryStore.DeletionOperation started = store.beginDeletion(4);
        assertEquals(UserRegistryStore.DELETE_STARTED, started.result);
        assertTrue(started.operationId > 0L);
        assertEquals(BUserDeletionResult.STAGE_IDENTITY_RESERVED,
                started.completedStage);

        UserRegistryStore.DeletionOperation repeated = store.beginDeletion(4);
        assertEquals(UserRegistryStore.DELETE_IN_PROGRESS, repeated.result);
        assertEquals(started.operationId, repeated.operationId);

        assertTrue(store.updateDeletionProgress(4, started.operationId,
                BUserDeletionResult.STAGE_PROCESSES_STOPPED));
        assertFalse(store.updateDeletionProgress(4, started.operationId,
                BUserDeletionResult.STAGE_IDENTITY_RESERVED));
        assertFalse(store.markDeletedAfterVerification(4, started.operationId));
        assertTrue(store.markDeletionRetryable(4, started.operationId,
                BUserDeletionResult.STAGE_PROCESSES_STOPPED,
                "PROCESS_STOP_INCOMPLETE", Arrays.asList("activity-service")));

        UserRegistryStore restarted = new UserRegistryStore(file);
        restarted.loadOrMigrate(Arrays.asList(4), Collections.<Integer>emptyList());
        UserRegistryStore.DeletionOperation resumed = restarted.beginDeletion(4);
        assertEquals(UserRegistryStore.DELETE_STARTED, resumed.result);
        assertEquals(started.operationId, resumed.operationId);
        assertTrue(restarted.updateDeletionProgress(4, started.operationId,
                BUserDeletionResult.STAGE_VERIFIED));
        assertTrue(restarted.markDeletedAfterVerification(4, started.operationId));
        assertFalse(restarted.isUserActive(4));
        assertEquals(BUserLifecycleState.DELETED,
                restarted.getRecord(4).lifecycleCode);
        assertFalse(restarted.markUserActive(4));
        assertEquals(UserRegistryStore.ADMISSION_REJECTED,
                restarted.reserveExplicitUserId(4));
        assertFalse(restarted.updateDeletionProgress(4, started.operationId,
                BUserDeletionResult.STAGE_VERIFIED));
    }

    @Test
    public void crashAfterDurableReservationBurnsIdAcrossRestart() throws Exception {
        File file = registryFile("registry-crash-window.bin");
        UserRegistryStore beforeCrash = new UserRegistryStore(file);
        beforeCrash.loadOrMigrate(Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList());

        int reserved = beforeCrash.reserveNextUserId();
        assertEquals(0, reserved);
        assertEquals(BUserLifecycleState.PROVISIONING,
                beforeCrash.getRecord(reserved).lifecycleCode);

        // Simulate process death before user.conf creation / ACTIVE promotion.
        UserRegistryStore afterRestart = new UserRegistryStore(file);
        afterRestart.loadOrMigrate(Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList());
        assertFalse(afterRestart.isUserActive(reserved));
        assertEquals(1, afterRestart.reserveNextUserId());
        assertEquals(1, afterRestart.getHighWaterUserId());
    }

    @Test
    public void malformedMagicTruncatedPayloadAndUnknownLifecycleFailClosed() throws Exception {
        File file = registryFile("registry-invalid-structure.bin");
        UserRegistryStore bootstrap = new UserRegistryStore(file);
        bootstrap.loadOrMigrate(Arrays.asList(3), Collections.<Integer>emptyList());
        byte[] valid = readFile(file);

        byte[] badMagic = valid.clone();
        badMagic[0] ^= 0x7f;
        writeFile(file, badMagic);
        assertRegistryRejected(file);

        byte[] truncated = Arrays.copyOf(valid, valid.length - 1);
        writeFile(file, truncated);
        assertRegistryRejected(file);

        // Header is 20 bytes. A one-record payload starts with high-water,
        // next operation sequence and count, followed by userId/lifecycle.
        byte[] unknownLifecycle = valid.clone();
        unknownLifecycle[43] = 0x7f;
        updatePayloadCrc(unknownLifecycle);
        writeFile(file, unknownLifecycle);
        assertRegistryRejected(file);
    }

    @Test
    public void deletionOperationIdsAreMonotonicAcrossUsersAndRestart() throws Exception {
        File file = registryFile("registry-operation-sequence.bin");
        UserRegistryStore store = new UserRegistryStore(file);
        store.loadOrMigrate(Arrays.asList(1, 2, 3), Collections.<Integer>emptyList());

        UserRegistryStore.DeletionOperation first = store.beginDeletion(1);
        UserRegistryStore.DeletionOperation second = store.beginDeletion(2);
        assertEquals(first.operationId + 1L, second.operationId);
        assertTrue(first.operationId > 0L);
        assertTrue(second.operationId > first.operationId);

        UserRegistryStore restarted = new UserRegistryStore(file);
        restarted.loadOrMigrate(Arrays.asList(1, 2, 3), Collections.<Integer>emptyList());
        UserRegistryStore.DeletionOperation third = restarted.beginDeletion(3);
        assertEquals(second.operationId + 1L, third.operationId);
    }

    @Test
    public void retryableDeletionRequiresErrorAndCannotClaimVerifiedStage() throws Exception {
        UserRegistryStore store = new UserRegistryStore(
                registryFile("registry-retry-validation.bin"));
        store.loadOrMigrate(Arrays.asList(5), Collections.<Integer>emptyList());
        UserRegistryStore.DeletionOperation started = store.beginDeletion(5);

        try {
            store.markDeletionRetryable(5, started.operationId,
                    BUserDeletionResult.STAGE_PROCESSES_STOPPED, "",
                    Arrays.asList("process-manager"));
            fail("empty error code must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }

        try {
            store.markDeletionRetryable(5, started.operationId,
                    BUserDeletionResult.STAGE_VERIFIED, "POSTCONDITION_FAILED",
                    Arrays.asList("filesystem"));
            fail("retryable status cannot claim VERIFIED");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }

        assertTrue(store.markDeletionRetryable(5, started.operationId,
                BUserDeletionResult.STAGE_PROCESSES_STOPPED, "STOP_FAILED",
                Arrays.asList("process-manager")));
        UserRegistryStore.UserRecordSnapshot record = store.getRecord(5);
        assertEquals(BUserLifecycleState.DELETE_FAILED_RETRYABLE, record.lifecycleCode);
        assertEquals("STOP_FAILED", record.errorCode);
        assertFalse(record.failureHistory.isEmpty());
        assertTrue(record.createdAtMillis > 0L);
        assertTrue(record.updatedAtMillis >= record.createdAtMillis);
    }

    @Test
    public void concurrentIndependentStoreInstancesNeverReturnDuplicateIds() throws Exception {
        File file = registryFile("registry-concurrent.bin");
        UserRegistryStore bootstrap = new UserRegistryStore(file);
        bootstrap.loadOrMigrate(Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList());

        int workers = 8;
        int perWorker = 20;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        Set<Integer> ids = ConcurrentHashMap.newKeySet();
        ArrayList<Future<?>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < workers; i++) {
                futures.add(executor.submit(() -> {
                    UserRegistryStore independent =
                            new UserRegistryStore(file);
                    independent.loadOrMigrate(Collections.<Integer>emptyList(),
                            Collections.<Integer>emptyList());
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("start barrier timed out");
                    }
                    for (int n = 0; n < perWorker; n++) {
                        int id = independent.reserveNextUserId();
                        if (!ids.add(id)) {
                            throw new AssertionError("duplicate ID " + id);
                        }
                    }
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertEquals(workers * perWorker, ids.size());
        UserRegistryStore after = new UserRegistryStore(file);
        after.loadOrMigrate(Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList());
        assertEquals(workers * perWorker - 1, after.getHighWaterUserId());
    }

    private void assertRegistryRejected(File file) throws Exception {
        try {
            new UserRegistryStore(file).loadOrMigrate(
                    Collections.<Integer>emptyList(),
                    Collections.<Integer>emptyList());
            fail("invalid registry must be rejected");
        } catch (IOException expected) {
            // Expected fail-closed behavior.
        }
    }

    private static void updatePayloadCrc(byte[] bytes) {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(bytes, 20, bytes.length - 20);
        long value = crc.getValue();
        for (int i = 0; i < 8; i++) {
            bytes[19 - i] = (byte) (value >>> (i * 8));
        }
    }

    private static byte[] readFile(File file) throws IOException {
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] data = new byte[(int) file.length()];
            int offset = 0;
            while (offset < data.length) {
                int count = input.read(data, offset, data.length - offset);
                if (count < 0) {
                    break;
                }
                offset += count;
            }
            if (offset != data.length) {
                throw new IOException("unexpected short registry read");
            }
            return data;
        }
    }

    private static void writeFile(File file, byte[] bytes) throws IOException {
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(bytes);
            output.flush();
        }
    }

    private static final class FaultStorage implements UserRegistryStore.Storage {
        byte[] data;
        boolean failNextWrite;

        @Override
        public byte[] read(File file) {
            return data == null ? null : data.clone();
        }

        @Override
        public void writeAtomically(File file, byte[] bytes) throws IOException {
            if (failNextWrite) {
                failNextWrite = false;
                throw new IOException("synthetic atomic commit failure");
            }
            data = bytes.clone();
        }
    }
}
