package top.niunaijun.blackbox.core.system.user;

import android.os.BadParcelableException;
import android.os.Parcel;
import android.os.Parcelable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Stable, result-bearing virtual-user deletion contract.
 *
 * C0 freezes this Parcelable only. AIDL exposes no result-returning deletion
 * method until the C2 deletion coordinator can report truthful completion.
 */
public final class BUserDeletionResult implements Parcelable {
    public static final int STATUS_SUCCESS = 0;
    public static final int STATUS_ALREADY_DELETED = 1;
    public static final int STATUS_NOT_FOUND = 2;
    public static final int STATUS_INVALID_PROTECTED_USER = 3;
    public static final int STATUS_IN_PROGRESS = 4;
    public static final int STATUS_PARTIAL_RETRYABLE = 5;
    public static final int STATUS_FAILED = 6;

    public static final int STAGE_NONE = 0;
    public static final int STAGE_IDENTITY_RESERVED = 1;
    public static final int STAGE_PROCESSES_STOPPED = 2;
    public static final int STAGE_RUNTIME_STOPPED = 3;
    public static final int STAGE_SUBSYSTEMS_PURGED = 4;
    public static final int STAGE_PACKAGES_UNINSTALLED = 5;
    public static final int STAGE_APP_DATA_REMOVED = 6;
    public static final int STAGE_HOST_METADATA_CLEANED = 7;
    public static final int STAGE_VERIFIED = 8;

    private static final int MAX_ERROR_CODE_BYTES = 128;
    private static final int MAX_FAILED_COMPONENTS = 64;
    private static final int MAX_FAILED_COMPONENT_BYTES = 256;

    public final int userId;
    public final long operationId;
    public final int statusCode;
    public final int completedStage;
    public final boolean retryable;
    public final String errorCode;
    public final List<String> failedComponents;

    public BUserDeletionResult(int userId, long operationId, int statusCode,
                               int completedStage, boolean retryable,
                               String errorCode, List<String> failedComponents) {
        validate(userId, operationId, statusCode, completedStage, retryable,
                errorCode, failedComponents);
        this.userId = userId;
        this.operationId = operationId;
        this.statusCode = statusCode;
        this.completedStage = completedStage;
        this.retryable = retryable;
        this.errorCode = errorCode;
        this.failedComponents = immutableCopy(failedComponents);
    }

    private BUserDeletionResult(Parcel source) {
        userId = source.readInt();
        operationId = source.readLong();
        statusCode = source.readInt();
        completedStage = source.readInt();
        int retryValue = source.readInt();
        if (retryValue != 0 && retryValue != 1) {
            throw new BadParcelableException("invalid retryable value");
        }
        retryable = retryValue == 1;
        errorCode = source.readString();
        ArrayList<String> components = source.createStringArrayList();
        if (components == null) {
            throw new BadParcelableException("failedComponents must not be null");
        }
        failedComponents = immutableCopy(components);
        try {
            validate(userId, operationId, statusCode, completedStage, retryable,
                    errorCode, failedComponents);
        } catch (IllegalArgumentException e) {
            throw new BadParcelableException(e);
        }
    }

    @Override
    public void writeToParcel(Parcel destination, int flags) {
        destination.writeInt(userId);
        destination.writeLong(operationId);
        destination.writeInt(statusCode);
        destination.writeInt(completedStage);
        destination.writeInt(retryable ? 1 : 0);
        destination.writeString(errorCode);
        destination.writeStringList(failedComponents);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<BUserDeletionResult> CREATOR =
            new Creator<BUserDeletionResult>() {
                @Override
                public BUserDeletionResult createFromParcel(Parcel source) {
                    return new BUserDeletionResult(source);
                }

                @Override
                public BUserDeletionResult[] newArray(int size) {
                    return new BUserDeletionResult[size];
                }
            };

    private static void validate(int userId, long operationId, int statusCode,
                                 int completedStage, boolean retryable,
                                 String errorCode, List<String> failedComponents) {
        if (userId < 0) {
            throw new IllegalArgumentException("userId must be non-negative");
        }
        if (operationId < 0L) {
            throw new IllegalArgumentException("operationId must be non-negative");
        }
        if (statusCode < STATUS_SUCCESS || statusCode > STATUS_FAILED) {
            throw new IllegalArgumentException("unknown deletion status code");
        }
        if (completedStage < STAGE_NONE || completedStage > STAGE_VERIFIED) {
            throw new IllegalArgumentException("unknown completed deletion stage");
        }
        if (errorCode != null
                && errorCode.getBytes(StandardCharsets.UTF_8).length > MAX_ERROR_CODE_BYTES) {
            throw new IllegalArgumentException("errorCode exceeds 128 UTF-8 bytes");
        }
        if (failedComponents == null
                || failedComponents.size() > MAX_FAILED_COMPONENTS) {
            throw new IllegalArgumentException("invalid failedComponents list");
        }
        for (String component : failedComponents) {
            if (component == null
                    || component.getBytes(StandardCharsets.UTF_8).length
                    > MAX_FAILED_COMPONENT_BYTES) {
                throw new IllegalArgumentException("invalid failed component");
            }
        }
        boolean noOperation = statusCode == STATUS_NOT_FOUND
                || statusCode == STATUS_INVALID_PROTECTED_USER;
        if (noOperation && operationId != 0L) {
            throw new IllegalArgumentException("status without an operation must use operationId 0");
        }
        if (!noOperation && operationId == 0L) {
            throw new IllegalArgumentException("status requires a durable operation ID");
        }
        if (statusCode == STATUS_SUCCESS
                && (completedStage != STAGE_VERIFIED || retryable
                || retryRequired(failedComponents) || errorCode != null)) {
            throw new IllegalArgumentException(
                    "SUCCESS requires VERIFIED, non-retryable completion without failures");
        }
        if (statusCode == STATUS_ALREADY_DELETED
                && (completedStage != STAGE_VERIFIED || retryable
                || retryRequired(failedComponents) || errorCode != null)) {
            throw new IllegalArgumentException(
                    "ALREADY_DELETED requires a verified terminal record");
        }
        if (statusCode == STATUS_NOT_FOUND
                && (completedStage != STAGE_NONE || retryable
                || retryRequired(failedComponents) || errorCode != null)) {
            throw new IllegalArgumentException("NOT_FOUND cannot carry operation state");
        }
        if (statusCode == STATUS_INVALID_PROTECTED_USER
                && (completedStage != STAGE_NONE || retryable
                || retryRequired(failedComponents))) {
            throw new IllegalArgumentException(
                    "INVALID_PROTECTED_USER cannot carry deletion progress");
        }
        if ((statusCode == STATUS_PARTIAL_RETRYABLE || statusCode == STATUS_FAILED)
                && (errorCode == null || errorCode.isEmpty())) {
            throw new IllegalArgumentException("failure status requires an errorCode");
        }
        if (statusCode == STATUS_PARTIAL_RETRYABLE
                && (!retryable || completedStage >= STAGE_VERIFIED)) {
            throw new IllegalArgumentException(
                    "PARTIAL_RETRYABLE must be retryable and pre-VERIFIED");
        }
        if (statusCode == STATUS_IN_PROGRESS
                && (retryable || completedStage >= STAGE_VERIFIED)) {
            throw new IllegalArgumentException(
                    "IN_PROGRESS cannot be retryable or claim VERIFIED");
        }
        if (statusCode != STATUS_PARTIAL_RETRYABLE && statusCode != STATUS_IN_PROGRESS
                && retryable) {
            throw new IllegalArgumentException("unexpected retryable status");
        }
    }

    private static boolean retryRequired(List<String> failedComponents) {
        return failedComponents != null && !failedComponents.isEmpty();
    }

    private static List<String> immutableCopy(List<String> values) {
        if (values == null || values.isEmpty()) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(values));
    }
}
