package top.niunaijun.blackbox.core.system.user;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class BUserDeletionCoordinatorTest {
    @Test
    public void missingUserReturnsNotFoundWithoutRunningStages() throws Exception {
        FakeJournal journal = new FakeJournal();
        journal.exists = false;
        FakeStages stages = new FakeStages();
        BUserDeletionResult result = coordinator(journal, stages).deleteUser(5);

        assertEquals(BUserDeletionResult.STATUS_NOT_FOUND, result.statusCode);
        assertEquals(0L, result.operationId);
        assertTrue(stages.executed.isEmpty());
    }

    @Test
    public void allVerifiedStagesArePersistedBeforeDeletedTombstone() throws Exception {
        FakeJournal journal = new FakeJournal();
        FakeStages stages = new FakeStages();
        BUserDeletionResult result = coordinator(journal, stages).deleteUser(5);

        assertEquals(BUserDeletionResult.STATUS_SUCCESS, result.statusCode);
        assertEquals(BUserDeletionResult.STAGE_VERIFIED, result.completedStage);
        assertTrue(journal.deleted);
        assertEquals(6, stages.executed.size());
        assertEquals(BUserDeletionResult.STAGE_PROCESSES_STOPPED, (int) stages.executed.get(0));
        assertEquals(BUserDeletionResult.STAGE_HOST_METADATA_CLEANED,
                (int) stages.executed.get(stages.executed.size() - 1));
    }

    @Test
    public void failedStagePersistsRetryableStateAndNeverReportsSuccess() throws Exception {
        FakeJournal journal = new FakeJournal();
        FakeStages stages = new FakeStages();
        stages.failStage = BUserDeletionResult.STAGE_RUNTIME_STOPPED;
        BUserDeletionResult result = coordinator(journal, stages).deleteUser(7);

        assertEquals(BUserDeletionResult.STATUS_PARTIAL_RETRYABLE, result.statusCode);
        assertTrue(result.retryable);
        assertEquals(BUserDeletionResult.STAGE_PROCESSES_STOPPED, result.completedStage);
        assertFalse(journal.deleted);
        assertTrue(journal.retryable);
        assertEquals(2, stages.executed.size());
    }

    @Test
    public void retryResumesSameOperationAfterLastCommittedStage() throws Exception {
        FakeJournal journal = new FakeJournal();
        FakeStages first = new FakeStages();
        first.failStage = BUserDeletionResult.STAGE_RUNTIME_STOPPED;
        BUserDeletionResult partial = coordinator(journal, first).deleteUser(8);
        assertEquals(BUserDeletionResult.STATUS_PARTIAL_RETRYABLE, partial.statusCode);
        long operationId = partial.operationId;

        FakeStages retry = new FakeStages();
        BUserDeletionResult completed = coordinator(journal, retry).deleteUser(8);

        assertEquals(BUserDeletionResult.STATUS_SUCCESS, completed.statusCode);
        assertEquals(operationId, completed.operationId);
        assertFalse(retry.executed.contains(BUserDeletionResult.STAGE_PROCESSES_STOPPED));
        assertTrue(retry.executed.contains(BUserDeletionResult.STAGE_RUNTIME_STOPPED));
        assertTrue(journal.deleted);
    }

    @Test
    public void failedFinalReadbackRemainsRetryable() throws Exception {
        FakeJournal journal = new FakeJournal();
        FakeStages stages = new FakeStages();
        stages.verify = false;
        BUserDeletionResult result = coordinator(journal, stages).deleteUser(9);

        assertEquals(BUserDeletionResult.STATUS_PARTIAL_RETRYABLE, result.statusCode);
        assertEquals(BUserDeletionResult.STAGE_HOST_METADATA_CLEANED, result.completedStage);
        assertFalse(journal.deleted);
        assertTrue(journal.retryable);
    }

    @Test
    public void restartAfterVerifiedStageOnlyRepeatsReadbackAndTombstone() throws Exception {
        FakeJournal journal = new FakeJournal();
        journal.deleting = true;
        journal.operationId = 77L;
        journal.completedStage = BUserDeletionResult.STAGE_VERIFIED;
        FakeStages stages = new FakeStages();

        BUserDeletionResult result = coordinator(journal, stages).deleteUser(11);

        assertEquals(BUserDeletionResult.STATUS_SUCCESS, result.statusCode);
        assertEquals(77L, result.operationId);
        assertTrue(stages.executed.isEmpty());
        assertTrue(journal.deleted);
    }

    @Test
    public void failedReplayVerificationAfterVerifiedNeverRegressesJournal() throws Exception {
        FakeJournal journal = new FakeJournal();
        journal.deleting = true;
        journal.operationId = 78L;
        journal.completedStage = BUserDeletionResult.STAGE_VERIFIED;
        FakeStages stages = new FakeStages();
        stages.verify = false;

        try {
            coordinator(journal, stages).deleteUser(12);
            fail("A previously VERIFIED operation must not become retryable success");
        } catch (IOException expected) {
            assertFalse(journal.deleted);
            assertTrue(journal.deleting);
            assertFalse(journal.retryable);
            assertEquals(BUserDeletionResult.STAGE_VERIFIED, journal.completedStage);
        }
    }

    @Test
    public void alreadyDeletedIsIdempotentAndDoesNotRunStages() throws Exception {
        FakeJournal journal = new FakeJournal();
        journal.deleted = true;
        journal.exists = true;
        journal.operationId = 42L;
        journal.completedStage = BUserDeletionResult.STAGE_VERIFIED;
        FakeStages stages = new FakeStages();

        BUserDeletionResult result = coordinator(journal, stages).deleteUser(10);

        assertEquals(BUserDeletionResult.STATUS_ALREADY_DELETED, result.statusCode);
        assertEquals(42L, result.operationId);
        assertTrue(stages.executed.isEmpty());
    }

    private static BUserDeletionCoordinator coordinator(FakeJournal journal, FakeStages stages) {
        return new BUserDeletionCoordinator(journal, stages);
    }

    private static final class FakeStages implements BUserDeletionCoordinator.StageExecutor {
        final List<Integer> executed = new ArrayList<>();
        int failStage = -1;
        boolean verify = true;

        @Override
        public String executeStage(int userId, long operationId, int stage) {
            executed.add(stage);
            return stage == failStage ? "SYNTHETIC_STAGE_FAILURE" : null;
        }

        @Override
        public boolean verifyDeletion(int userId, long operationId) {
            return verify;
        }
    }

    private static final class FakeJournal implements BUserDeletionCoordinator.Journal {
        boolean exists = true;
        boolean deleting;
        boolean retryable;
        boolean deleted;
        long operationId;
        int completedStage;

        @Override
        public UserRegistryStore.DeletionOperation beginDeletion(int userId) {
            if (!exists) {
                return new UserRegistryStore.DeletionOperation(
                        UserRegistryStore.DELETE_NOT_FOUND, 0L,
                        BUserDeletionResult.STAGE_NONE, false, null,
                        Collections.<String>emptyList());
            }
            if (deleted) {
                return new UserRegistryStore.DeletionOperation(
                        UserRegistryStore.DELETE_ALREADY_DELETED, operationId,
                        BUserDeletionResult.STAGE_VERIFIED, false, null,
                        Collections.<String>emptyList());
            }
            if (deleting) {
                return new UserRegistryStore.DeletionOperation(
                        UserRegistryStore.DELETE_IN_PROGRESS, operationId,
                        completedStage, retryable, null,
                        Collections.<String>emptyList());
            }
            if (operationId == 0L) {
                operationId = 1L;
            }
            deleting = true;
            retryable = false;
            if (completedStage == BUserDeletionResult.STAGE_NONE) {
                completedStage = BUserDeletionResult.STAGE_IDENTITY_RESERVED;
            }
            return new UserRegistryStore.DeletionOperation(
                    UserRegistryStore.DELETE_STARTED, operationId,
                    completedStage, false, null,
                    Collections.<String>emptyList());
        }

        @Override
        public boolean updateProgress(int userId, long id, int stage) {
            if (!deleting || id != operationId || stage < completedStage) {
                return false;
            }
            completedStage = stage;
            return true;
        }

        @Override
        public boolean markRetryable(int userId, long id, int stage,
                                     String errorCode, List<String> failedComponents) {
            if (!deleting || id != operationId || stage > completedStage
                    || stage >= BUserDeletionResult.STAGE_VERIFIED) {
                return false;
            }
            completedStage = stage;
            deleting = false;
            retryable = true;
            return true;
        }

        @Override
        public boolean markDeleted(int userId, long id) {
            if (!deleting || id != operationId
                    || completedStage != BUserDeletionResult.STAGE_VERIFIED) {
                return false;
            }
            deleted = true;
            deleting = false;
            retryable = false;
            return true;
        }
    }
}
