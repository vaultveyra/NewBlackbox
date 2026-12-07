package top.niunaijun.blackbox.core.system.am;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.RuntimeEnvironment;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class JobOwnerStoreTest {
    private static final File FILE = new File("/tmp/job-owner-registry-test.bin");

    private static JobOwnerStore.Owner owner(int userId, String packageName,
                                             String processName, int originalJobId) {
        return new JobOwnerStore.Owner(
                userId, packageName, processName, originalJobId);
    }

    private static JobOwnerStore store(MemoryStorage storage) {
        return new JobOwnerStore(FILE, storage);
    }

    @Test
    public void duplicateOriginalJobIdsAcrossUsersReceiveDistinctHostIds()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        JobOwnerStore store = store(storage);

        JobOwnerStore.JobEntry userFive = store.reserveJob(
                owner(5, "com.example.alpha", "com.example.alpha", 42),
                3, Collections.<Integer>emptySet());
        JobOwnerStore.JobEntry userSix = store.reserveJob(
                owner(6, "com.example.alpha", "com.example.alpha", 42),
                4, Collections.<Integer>emptySet());

        assertTrue(userFive.hostJobId != userSix.hostJobId);
        assertEquals(2, store.loadAll().size());
        assertEquals(5, store.findByHostJobId(userFive.hostJobId)
                .owner.virtualUserId);
        assertEquals(6, store.findByHostJobId(userSix.hostJobId)
                .owner.virtualUserId);
    }

    @Test
    public void proxyBpidCannotBeLeasedByAnotherVirtualProcess()
            throws Exception {
        JobOwnerStore store = store(new MemoryStorage());
        store.reserveJob(owner(5, "com.example.alpha",
                        "com.example.alpha", 1),
                7, Collections.<Integer>emptySet());

        try {
            store.reserveJob(owner(6, "com.example.beta",
                            "com.example.beta:remote", 2),
                    7, Collections.<Integer>emptySet());
            fail("one proxy bpid cannot be assigned to different owners");
        } catch (IOException expected) {
            // Expected fail-closed slot ownership conflict.
        }
        assertEquals(1, store.loadAll().size());
        assertTrue(store.isBpidReserved(7));
    }

    @Test
    public void processJobsShareSlotGenerationUntilLastVerifiedRemoval()
            throws Exception {
        JobOwnerStore store = store(new MemoryStorage());
        JobOwnerStore.Owner first = owner(
                5, "com.example.alpha", "com.example.alpha", 10);
        JobOwnerStore.Owner second = owner(
                5, "com.example.alpha", "com.example.alpha", 11);

        JobOwnerStore.JobEntry a = store.reserveJob(
                first, 9, Collections.<Integer>emptySet());
        JobOwnerStore.JobEntry b = store.reserveJob(
                second, 9, Collections.<Integer>emptySet());
        assertEquals(a.slotLeaseGeneration, b.slotLeaseGeneration);
        assertTrue(store.isBpidReserved(9));

        assertTrue(store.removeAfterHostAbsence(a.hostJobId, true));
        assertTrue(store.isBpidReserved(9));
        assertEquals(1, store.loadAll().size());

        assertTrue(store.removeAfterHostAbsence(b.hostJobId, true));
        assertFalse(store.isBpidReserved(9));

        JobOwnerStore.JobEntry nextOwner = store.reserveJob(
                owner(6, "com.example.beta", "com.example.beta", 12),
                9, Collections.<Integer>emptySet());
        assertTrue(nextOwner.slotLeaseGeneration > a.slotLeaseGeneration);
        assertTrue(store.isBpidReserved(9));
    }

    @Test
    public void allocatorSkipsHostSchedulerIdsAlreadyInUse()
            throws Exception {
        JobOwnerStore store = store(new MemoryStorage());
        Set<Integer> occupied = new HashSet<>(Arrays.asList(
                1_000_000_000, 1_000_000_001, 1_000_000_003));

        JobOwnerStore.JobEntry first = store.reserveJob(
                owner(1, "com.example.one", "com.example.one", 1),
                0, occupied);
        JobOwnerStore.JobEntry second = store.reserveJob(
                owner(2, "com.example.two", "com.example.two", 1),
                1, occupied);

        assertEquals(1_000_000_002, first.hostJobId);
        assertEquals(1_000_000_004, second.hostJobId);
    }

    @Test
    public void scheduleAndCancelTransitionsRequireIndependentReadback()
            throws Exception {
        JobOwnerStore store = store(new MemoryStorage());
        JobOwnerStore.JobEntry reserved = store.reserveJob(
                owner(3, "com.example.three", "com.example.three", 3),
                2, Collections.<Integer>emptySet());

        assertFalse(store.markHostScheduled(reserved.hostJobId, false));
        assertEquals(JobOwnerStore.STATE_RESERVED,
                store.findByHostJobId(reserved.hostJobId).state);

        assertTrue(store.markHostScheduled(reserved.hostJobId, true));
        assertEquals(JobOwnerStore.STATE_ACTIVE,
                store.findByHostJobId(reserved.hostJobId).state);

        assertTrue(store.markCancelPending(reserved.hostJobId));
        assertEquals(JobOwnerStore.STATE_CANCEL_PENDING,
                store.findByHostJobId(reserved.hostJobId).state);
        assertFalse(store.removeAfterHostAbsence(reserved.hostJobId, false));
        assertNotNull(store.findByHostJobId(reserved.hostJobId));

        assertTrue(store.removeAfterHostAbsence(reserved.hostJobId, true));
        assertNull(store.findByHostJobId(reserved.hostJobId));
    }

    @Test
    public void failedAtomicWritePreservesCommittedStateAndBytes()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        JobOwnerStore store = store(storage);
        JobOwnerStore.JobEntry existing = store.reserveJob(
                owner(1, "com.example.one", "com.example.one", 1),
                1, Collections.<Integer>emptySet());
        byte[] committed = storage.bytes.clone();

        storage.failNextWrite = true;
        try {
            store.reserveJob(owner(2, "com.example.two",
                            "com.example.two", 2),
                    2, Collections.<Integer>emptySet());
            fail("injected AtomicFile failure must propagate");
        } catch (IOException expected) {
            // Expected.
        }

        assertArrayEquals(committed, storage.bytes);
        List<JobOwnerStore.JobEntry> entries = store.loadAll();
        assertEquals(1, entries.size());
        assertEquals(existing.hostJobId, entries.get(0).hostJobId);
    }

    @Test
    public void failedIndependentReadbackNeverReportsCommitSuccess()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        JobOwnerStore store = store(storage);
        storage.corruptNextRead = true;

        try {
            store.reserveJob(owner(1, "com.example.one",
                            "com.example.one", 1),
                    1, Collections.<Integer>emptySet());
            fail("readback mismatch must not report a reservation result");
        } catch (IOException expected) {
            // Expected.
        }
    }

    @Test
    public void exactUserPurgeRequiresAbsenceProofAndPreservesSibling()
            throws Exception {
        JobOwnerStore store = store(new MemoryStorage());
        JobOwnerStore.JobEntry targetA = store.reserveJob(
                owner(5, "com.example.alpha", "com.example.alpha", 10),
                5, Collections.<Integer>emptySet());
        JobOwnerStore.JobEntry targetB = store.reserveJob(
                owner(5, "com.example.alpha", "com.example.alpha", 11),
                5, Collections.<Integer>emptySet());
        JobOwnerStore.JobEntry sibling = store.reserveJob(
                owner(6, "com.example.beta", "com.example.beta", 10),
                6, Collections.<Integer>emptySet());

        assertFalse(store.removeUserAfterHostAbsence(
                5, Collections.singleton(targetA.hostJobId)));
        assertEquals(3, store.loadAll().size());

        Set<Integer> absent = new HashSet<>(Arrays.asList(
                targetA.hostJobId, targetB.hostJobId));
        assertTrue(store.removeUserAfterHostAbsence(5, absent));
        assertTrue(store.removeUserAfterHostAbsence(5, absent));
        assertEquals(1, store.loadAll().size());
        assertEquals(sibling.hostJobId, store.loadAll().get(0).hostJobId);
        assertFalse(store.isBpidReserved(5));
        assertTrue(store.isBpidReserved(6));
    }

    @Test
    public void restartRoundTripPreservesOwnerHostIdsAndSlotGeneration()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        JobOwnerStore first = store(storage);
        JobOwnerStore.JobEntry a = first.reserveJob(
                owner(8, "com.example.eight", "com.example.eight", 80),
                12, Collections.<Integer>emptySet());
        JobOwnerStore.JobEntry b = first.reserveJob(
                owner(8, "com.example.eight", "com.example.eight", 81),
                12, Collections.<Integer>emptySet());
        assertTrue(first.markHostScheduled(a.hostJobId, true));

        JobOwnerStore afterRestart = store(storage);
        JobOwnerStore.JobEntry restoredA =
                afterRestart.findByHostJobId(a.hostJobId);
        JobOwnerStore.JobEntry restoredB =
                afterRestart.findByHostJobId(b.hostJobId);

        assertNotNull(restoredA);
        assertNotNull(restoredB);
        assertEquals(JobOwnerStore.STATE_ACTIVE, restoredA.state);
        assertEquals(a.slotLeaseGeneration, restoredB.slotLeaseGeneration);
        assertEquals(2, afterRestart.loadAll().size());
        assertTrue(afterRestart.isBpidReserved(12));

        JobOwnerStore.JobEntry afterRestartNext = afterRestart.reserveJob(
                owner(9, "com.example.nine", "com.example.nine", 90),
                13, Collections.<Integer>emptySet());
        assertTrue(afterRestartNext.hostJobId > b.hostJobId);
        assertTrue(afterRestartNext.slotLeaseGeneration > b.slotLeaseGeneration);
    }

    @Test
    public void corruptHeaderVersionChecksumTruncationAndStateFailClosed()
            throws Exception {
        MemoryStorage validStorage = new MemoryStorage();
        JobOwnerStore validStore = store(validStorage);
        validStore.reserveJob(owner(1, "com.example.one",
                        "com.example.one", 1),
                1, Collections.<Integer>emptySet());
        byte[] valid = validStorage.bytes.clone();

        byte[] badMagic = valid.clone();
        badMagic[0] ^= 0x40;
        assertCorrupt(badMagic);

        byte[] badVersion = valid.clone();
        ByteBuffer.wrap(badVersion).putInt(4, 99);
        assertCorrupt(badVersion);

        byte[] badChecksum = valid.clone();
        badChecksum[badChecksum.length - 1] ^= 0x01;
        assertCorrupt(badChecksum);

        byte[] truncated = Arrays.copyOf(valid, valid.length - 1);
        assertCorrupt(truncated);

        byte[] badState = valid.clone();
        ByteBuffer.wrap(badState).putInt(badState.length - 4, 99);
        rewritePayloadChecksum(badState);
        assertCorrupt(badState);
    }

    @Test
    public void duplicateOwnerReservationAndInvalidIdentityAreRejected()
            throws Exception {
        JobOwnerStore store = store(new MemoryStorage());
        JobOwnerStore.Owner owner = owner(
                4, "com.example.four", "com.example.four", 4);
        store.reserveJob(owner, 4, Collections.<Integer>emptySet());

        try {
            store.reserveJob(owner, 4, Collections.<Integer>emptySet());
            fail("duplicate owner key must be rejected");
        } catch (IOException expected) {
            // Expected.
        }
        assertEquals(1, store.loadAll().size());

        assertInvalidOwner(-1, "com.example.bad", "com.example.bad", 1);
        assertInvalidOwner(1, "", "com.example.bad", 1);
        assertInvalidOwner(1, "com.example.bad", "com.example.bad", -1);
        try {
            store.reserveJob(owner(1, "com.example.bad",
                            "com.example.bad", 1),
                    50, Collections.<Integer>emptySet());
            fail("bpid outside the declared proxy pool must be rejected");
        } catch (IOException expected) {
            // Expected.
        }
    }

    @Test
    public void concurrentStoreInstancesAllocateUniqueHostIdsAndOneProcessLease()
            throws Exception {
        final MemoryStorage storage = new MemoryStorage();
        final int workerCount = 20;
        final CountDownLatch ready = new CountDownLatch(workerCount);
        final CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        try {
            List<Future<JobOwnerStore.JobEntry>> futures =
                    new java.util.ArrayList<>();
            for (int i = 0; i < workerCount; i++) {
                final int originalJobId = 100 + i;
                futures.add(executor.submit(() -> {
                    JobOwnerStore independentInstance = store(storage);
                    ready.countDown();
                    if (!start.await(2, TimeUnit.SECONDS)) {
                        throw new IOException("concurrency barrier timed out");
                    }
                    return independentInstance.reserveJob(
                            owner(12, "com.example.concurrent",
                                    "com.example.concurrent", originalJobId),
                            21, Collections.<Integer>emptySet());
                }));
            }

            assertTrue("all writer threads must reach the start barrier",
                    ready.await(2, TimeUnit.SECONDS));
            start.countDown();

            Set<Integer> hostIds = new HashSet<>();
            Set<Long> generations = new HashSet<>();
            for (Future<JobOwnerStore.JobEntry> future : futures) {
                JobOwnerStore.JobEntry entry = future.get(5, TimeUnit.SECONDS);
                assertTrue("host Job IDs must be unique",
                        hostIds.add(entry.hostJobId));
                generations.add(entry.slotLeaseGeneration);
            }

            assertEquals(workerCount, hostIds.size());
            assertEquals("one virtual process must keep one slot generation",
                    1, generations.size());
            assertEquals(workerCount, store(storage).loadAll().size());
            assertTrue(store(storage).isBpidReserved(21));
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void oneVirtualProcessCannotAcquireSecondProxySlot()
            throws Exception {
        JobOwnerStore store = store(new MemoryStorage());
        store.reserveJob(owner(14, "com.example.fourteen",
                        "com.example.fourteen", 1),
                14, Collections.<Integer>emptySet());

        try {
            store.reserveJob(owner(14, "com.example.fourteen",
                            "com.example.fourteen", 2),
                    15, Collections.<Integer>emptySet());
            fail("one exact virtual process cannot hold two proxy slots");
        } catch (IOException expected) {
            // Expected: process owner already has bpid 14 leased.
        }

        assertEquals(1, store.loadAll().size());
        assertTrue(store.isBpidReserved(14));
        assertFalse(store.isBpidReserved(15));
    }

    @Test
    public void atomicFileStorageRoundTripsDurableOwnerAndSlotLease()
            throws Exception {
        File directory = new File(RuntimeEnvironment.getApplication()
                .getCacheDir(), "job-owner-store-" + System.nanoTime());
        assertTrue(directory.mkdirs() || directory.isDirectory());
        File file = new File(directory, "job-owner-registry.bin");

        JobOwnerStore firstProcess = new JobOwnerStore(file);
        JobOwnerStore.JobEntry reserved = firstProcess.reserveJob(
                owner(18, "com.example.atomic", "com.example.atomic", 180),
                18, Collections.<Integer>emptySet());
        assertTrue(file.isFile());
        assertTrue(firstProcess.markHostScheduled(reserved.hostJobId, true));

        JobOwnerStore afterRestart = new JobOwnerStore(file);
        JobOwnerStore.JobEntry restored =
                afterRestart.findByHostJobId(reserved.hostJobId);
        assertNotNull(restored);
        assertEquals(18, restored.owner.virtualUserId);
        assertEquals("com.example.atomic", restored.owner.virtualPackageName);
        assertEquals(180, restored.owner.originalJobId);
        assertEquals(18, restored.proxyBpid);
        assertEquals(reserved.slotLeaseGeneration,
                restored.slotLeaseGeneration);
        assertEquals(JobOwnerStore.STATE_ACTIVE, restored.state);
        assertTrue(afterRestart.isBpidReserved(18));

        File backup = new File(file.getPath() + ".bak");
        file.delete();
        backup.delete();
        directory.delete();
    }

    @Test
    public void hostJobIdAllocatorWrapsWithoutReusingOccupiedIds()
            throws Exception {
        MemoryStorage initialStorage = new MemoryStorage();
        JobOwnerStore initialStore = store(initialStorage);
        JobOwnerStore.JobEntry existing = initialStore.reserveJob(
                owner(20, "com.example.twenty", "com.example.twenty", 200),
                20, Collections.<Integer>emptySet());

        byte[] wrappedState = initialStorage.bytes.clone();
        ByteBuffer.wrap(wrappedState).putInt(20, Integer.MAX_VALUE);
        rewritePayloadChecksum(wrappedState);

        JobOwnerStore wrappedStore = store(new MemoryStorage(wrappedState));
        JobOwnerStore.JobEntry atMaximum = wrappedStore.reserveJob(
                owner(21, "com.example.twentyone", "com.example.twentyone", 210),
                21, Collections.<Integer>emptySet());
        JobOwnerStore.JobEntry afterWrap = wrappedStore.reserveJob(
                owner(22, "com.example.twentytwo", "com.example.twentytwo", 220),
                22, Collections.<Integer>emptySet());

        assertEquals(Integer.MAX_VALUE, atMaximum.hostJobId);
        assertEquals(1_000_000_001, afterWrap.hostJobId);
        assertNotEquals(existing.hostJobId, atMaximum.hostJobId);
        assertNotEquals(existing.hostJobId, afterWrap.hostJobId);
        assertEquals(3, wrappedStore.loadAll().size());
    }

    @Test
    public void missingHostPendingSnapshotFailsClosedWithoutWriting()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        JobOwnerStore store = store(storage);
        try {
            store.reserveJob(owner(1, "com.example.one",
                            "com.example.one", 1),
                    1, null);
            fail("missing host pending-job snapshot must fail closed");
        } catch (IOException expected) {
            // Expected: null is not evidence that the host namespace is empty.
        }
        assertNull(storage.bytes);
        assertTrue(store.loadAll().isEmpty());

        JobOwnerStore.JobEntry validEmptySnapshot = store.reserveJob(
                owner(1, "com.example.one", "com.example.one", 1),
                1, Collections.<Integer>emptySet());
        assertNotNull(validEmptySnapshot);
        assertEquals(1, store.loadAll().size());
    }

    @Test
    public void persistedDuplicateHostIdsAndDuplicateOwnerKeysFailClosed()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        JobOwnerStore store = store(storage);
        JobOwnerStore.JobEntry first = store.reserveJob(
                owner(1, "com.example.one", "com.example.one", 1),
                1, Collections.<Integer>emptySet());
        JobOwnerStore.JobEntry second = store.reserveJob(
                owner(2, "com.example.two", "com.example.two", 2),
                2, Collections.<Integer>emptySet());
        assertTrue(first.hostJobId != second.hostJobId);

        byte[] duplicateHost = storage.bytes.clone();
        int[][] offsets = recordOffsets(duplicateHost);
        ByteBuffer.wrap(duplicateHost).putInt(
                offsets[1][1], first.hostJobId);
        rewritePayloadChecksum(duplicateHost);
        assertCorrupt(duplicateHost);

        byte[] duplicateOwner = storage.bytes.clone();
        offsets = recordOffsets(duplicateOwner);
        // Keep host IDs distinct but rewrite the second logical owner key to
        // exactly match the first user/package/process/originalJobId.
        ByteBuffer.wrap(duplicateOwner).putInt(
                offsets[1][0], 1); // virtualUserId
        ByteBuffer.wrap(duplicateOwner).putInt(
                offsets[1][2], 1); // originalJobId
        int firstPackageLength = ByteBuffer.wrap(duplicateOwner).getInt(20 + 4 + 8 + 4);
        int secondPackageLengthOffset = offsets[1][3];
        int firstPackageLengthOffset = offsets[0][3];
        assertEquals(firstPackageLength,
                ByteBuffer.wrap(duplicateOwner).getInt(secondPackageLengthOffset));
        assertEquals(firstPackageLength,
                ByteBuffer.wrap(duplicateOwner).getInt(firstPackageLengthOffset));
        // The package and process bytes differ, so also copy the first
        // variable-length identity strings into the second record.
        copyEncodedString(duplicateOwner, firstPackageLengthOffset,
                secondPackageLengthOffset);
        copyEncodedString(duplicateOwner, offsets[0][4], offsets[1][4]);
        rewritePayloadChecksum(duplicateOwner);
        assertCorrupt(duplicateOwner);
    }

    @Test
    public void identityLengthAndSlotGenerationExhaustionFailClosed()
            throws Exception {
        char[] tooLongChars = new char[1025];
        Arrays.fill(tooLongChars, 'x');
        String tooLong = new String(tooLongChars);
        assertInvalidOwner(1, tooLong, "com.example.one", 1);

        MemoryStorage initial = new MemoryStorage();
        JobOwnerStore store = store(initial);
        store.reserveJob(owner(1, "com.example.one", "com.example.one", 1),
                1, Collections.<Integer>emptySet());
        byte[] exhausted = initial.bytes.clone();
        ByteBuffer.wrap(exhausted).putLong(24, Long.MAX_VALUE);
        rewritePayloadChecksum(exhausted);

        JobOwnerStore exhaustedStore = store(new MemoryStorage(exhausted));
        assertEquals(1, exhaustedStore.loadAll().size());
        try {
            exhaustedStore.reserveJob(owner(2, "com.example.two",
                            "com.example.two", 2),
                    2, Collections.<Integer>emptySet());
            fail("slot lease generation overflow must fail closed");
        } catch (IOException expected) {
            // Expected.
        }
    }

    /**
     * Per record returns [userIdOffset, hostJobIdOffset, originalJobIdOffset,
     * packageLengthOffset, processLengthOffset].
     */
    private static int[][] recordOffsets(byte[] bytes) throws IOException {
        int cursor = 20;
        cursor += 4 + 8; // next host ID + next slot generation
        int count = ByteBuffer.wrap(bytes).getInt(cursor);
        cursor += 4;
        int[][] offsets = new int[count][5];
        for (int i = 0; i < count; i++) {
            offsets[i][3] = cursor;
            int packageLength = ByteBuffer.wrap(bytes).getInt(cursor);
            cursor += 4 + packageLength;
            offsets[i][4] = cursor;
            int processLength = ByteBuffer.wrap(bytes).getInt(cursor);
            cursor += 4 + processLength;
            offsets[i][0] = cursor; // userId
            cursor += 4;
            offsets[i][2] = cursor; // originalJobId
            cursor += 4;
            offsets[i][1] = cursor; // hostJobId
            cursor += 4 + 4 + 8 + 4; // host ID, bpid, generation, state
        }
        if (cursor != bytes.length) {
            throw new IOException("Unexpected Job owner test fixture layout");
        }
        return offsets;
    }

    private static void copyEncodedString(byte[] bytes, int fromOffset,
                                          int toOffset) {
        int length = ByteBuffer.wrap(bytes).getInt(fromOffset);
        byte[] encoded = Arrays.copyOfRange(
                bytes, fromOffset, fromOffset + 4 + length);
        System.arraycopy(encoded, 0, bytes, toOffset, encoded.length);
    }

    private static void assertInvalidOwner(int userId, String packageName,
                                           String processName, int jobId) {
        try {
            owner(userId, packageName, processName, jobId);
            fail("invalid owner identity must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    private static void assertCorrupt(byte[] bytes) throws Exception {
        MemoryStorage corrupt = new MemoryStorage(bytes);
        JobOwnerStore store = store(corrupt);
        try {
            store.loadAll();
            fail("corrupt/unknown registry must fail closed");
        } catch (IOException expected) {
            // Expected.
        }
    }

    private static void rewritePayloadChecksum(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes, 20, bytes.length - 20);
        ByteBuffer.wrap(bytes).putLong(12, crc.getValue());
    }

    private static final class MemoryStorage implements JobOwnerStore.Storage {
        byte[] bytes;
        boolean failNextWrite;
        boolean corruptNextRead;

        MemoryStorage() {
        }

        MemoryStorage(byte[] initial) {
            bytes = initial == null ? null : initial.clone();
        }

        @Override
        public byte[] read(File file) {
            if (bytes == null) {
                return null;
            }
            byte[] copy = bytes.clone();
            if (corruptNextRead) {
                corruptNextRead = false;
                copy[copy.length - 1] ^= 0x01;
            }
            return copy;
        }

        @Override
        public void writeAtomically(File file, byte[] value) throws IOException {
            if (failNextWrite) {
                failNextWrite = false;
                throw new IOException("injected atomic-write failure");
            }
            bytes = value.clone();
        }
    }
}
