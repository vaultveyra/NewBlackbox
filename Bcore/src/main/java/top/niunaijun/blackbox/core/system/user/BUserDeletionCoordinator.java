package top.niunaijun.blackbox.core.system.user;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

/**
 * Durable, resumable orchestration for virtual-user deletion.
 *
 * A stage is persisted only after its executor reports verified completion.
 * Missing or failed cleanup hooks produce a retryable result and never
 * advance the journal or report success.
 */
public final class BUserDeletionCoordinator {
    public interface Journal {
        UserRegistryStore.DeletionOperation beginDeletion(int userId) throws IOException;
        boolean updateProgress(int userId, long operationId, int completedStage)
                throws IOException;
        boolean markRetryable(int userId, long operationId, int completedStage,
                              String errorCode, List<String> failedComponents)
                throws IOException;
        boolean markDeleted(int userId, long operationId) throws IOException;
    }

    public interface StageExecutor {
        /** Returns null only when the stage has completed and was verified. */
        String executeStage(int userId, long operationId, int stage);
        /** Independent final readback; true only when every required postcondition holds. */
        boolean verifyDeletion(int userId, long operationId);
    }

    private final Journal mJournal;
    private final StageExecutor mStages;

    public BUserDeletionCoordinator(Journal journal, StageExecutor stages) {
        if (journal == null || stages == null) {
            throw new IllegalArgumentException("journal and stage executor are required");
        }
        mJournal = journal;
        mStages = stages;
    }

    public BUserDeletionResult deleteUser(int userId) throws IOException {
        if (userId < 0) {
            throw new IllegalArgumentException("virtual user ID must be non-negative");
        }

        UserRegistryStore.DeletionOperation operation =
                mJournal.beginDeletion(userId);
        if (operation.result == UserRegistryStore.DELETE_NOT_FOUND) {
            return result(userId, 0L, BUserDeletionResult.STATUS_NOT_FOUND,
                    BUserDeletionResult.STAGE_NONE, false, null,
                    Collections.<String>emptyList());
        }
        if (operation.result == UserRegistryStore.DELETE_ALREADY_DELETED) {
            return result(userId, operation.operationId,
                    BUserDeletionResult.STATUS_ALREADY_DELETED,
                    BUserDeletionResult.STAGE_VERIFIED, false, null,
                    Collections.<String>emptyList());
        }
        if (operation.result != UserRegistryStore.DELETE_STARTED
                && operation.result != UserRegistryStore.DELETE_IN_PROGRESS) {
            throw new IOException("Unknown deletion journal result");
        }
        if (operation.operationId <= 0L
                || operation.completedStage < BUserDeletionResult.STAGE_IDENTITY_RESERVED
                || operation.completedStage > BUserDeletionResult.STAGE_VERIFIED) {
            throw new IOException("Deletion journal contains invalid operation progress");
        }

        int completedStage = operation.completedStage;
        for (int stage = completedStage + 1;
             stage <= BUserDeletionResult.STAGE_HOST_METADATA_CLEANED;
             stage++) {
            String failureCode;
            try {
                failureCode = mStages.executeStage(userId, operation.operationId, stage);
            } catch (RuntimeException failure) {
                failureCode = "STAGE_EXECUTOR_EXCEPTION";
            }
            if (failureCode != null) {
                return retryable(userId, operation.operationId, completedStage,
                        failureCode, stageName(stage));
            }
            if (!mJournal.updateProgress(userId, operation.operationId, stage)) {
                throw new IOException("Deletion progress commit was rejected at stage " + stage);
            }
            completedStage = stage;
        }

        boolean verified;
        try {
            verified = mStages.verifyDeletion(userId, operation.operationId);
        } catch (RuntimeException failure) {
            verified = false;
        }
        if (!verified) {
            // After VERIFIED is durable, the only recovery action is to repeat
            // readback and the final tombstone. The journal cannot safely
            // regress an already-verified operation to a prior stage.
            if (completedStage >= BUserDeletionResult.STAGE_VERIFIED) {
                throw new IOException(
                        "Previously VERIFIED deletion failed independent replay verification");
            }
            return retryable(userId, operation.operationId, completedStage,
                    "POSTCONDITION_VERIFY_FAILED", "POSTCONDITION_VERIFICATION");
        }

        // A crash between the VERIFIED journal write and the DELETED tombstone
        // is recovered by repeating verification and committing only the
        // terminal tombstone; destructive stages are not replayed.
        if (completedStage < BUserDeletionResult.STAGE_VERIFIED
                && !mJournal.updateProgress(userId, operation.operationId,
                BUserDeletionResult.STAGE_VERIFIED)) {
            throw new IOException("Could not persist VERIFIED deletion progress");
        }
        if (!mJournal.markDeleted(userId, operation.operationId)) {
            throw new IOException("Registry refused final DELETED tombstone");
        }
        return result(userId, operation.operationId, BUserDeletionResult.STATUS_SUCCESS,
                BUserDeletionResult.STAGE_VERIFIED, false, null,
                Collections.<String>emptyList());
    }

    private BUserDeletionResult retryable(int userId, long operationId,
                                          int completedStage, String errorCode,
                                          String failedComponent) throws IOException {
        List<String> failed = Collections.singletonList(failedComponent);
        if (!mJournal.markRetryable(userId, operationId, completedStage,
                errorCode, failed)) {
            throw new IOException("Could not persist retryable deletion state");
        }
        return result(userId, operationId,
                BUserDeletionResult.STATUS_PARTIAL_RETRYABLE,
                completedStage, true, errorCode, failed);
    }

    private static String stageName(int stage) {
        switch (stage) {
            case BUserDeletionResult.STAGE_PROCESSES_STOPPED:
                return "PROCESSES_STOPPED";
            case BUserDeletionResult.STAGE_RUNTIME_STOPPED:
                return "RUNTIME_STOPPED";
            case BUserDeletionResult.STAGE_SUBSYSTEMS_PURGED:
                return "SUBSYSTEMS_PURGED";
            case BUserDeletionResult.STAGE_PACKAGES_UNINSTALLED:
                return "PACKAGES_UNINSTALLED";
            case BUserDeletionResult.STAGE_APP_DATA_REMOVED:
                return "APP_DATA_REMOVED";
            case BUserDeletionResult.STAGE_HOST_METADATA_CLEANED:
                return "HOST_METADATA_CLEANED";
            default:
                return "UNKNOWN_STAGE";
        }
    }

    private static BUserDeletionResult result(int userId, long operationId,
                                               int status, int completedStage,
                                               boolean retryable, String errorCode,
                                               List<String> failedComponents) {
        return new BUserDeletionResult(userId, operationId, status, completedStage,
                retryable, errorCode, failedComponents);
    }
}
