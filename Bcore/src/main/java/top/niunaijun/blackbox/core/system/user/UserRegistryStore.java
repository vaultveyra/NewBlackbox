package top.niunaijun.blackbox.core.system.user;

import androidx.core.util.AtomicFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;

/**
 * Durable, versioned registry for virtual-user identity and lifecycle state.
 *
 * The registry is deliberately separate from user.conf and accounts.conf.
 * It never changes legacy Parcel formats and never infers package ownership
 * for numeric-only AccountManager records.
 */
public final class UserRegistryStore {
    private static final int MAGIC = 0x56565247; // "VVRG"
    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_FILE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_RECORDS = 100000;
    private static final int MAX_ERROR_CODE_BYTES = 128;
    private static final int MAX_FAILED_COMPONENTS = 64;
    private static final int MAX_FAILED_COMPONENT_BYTES = 256;
    private static final int MAX_FAILURE_HISTORY = 64;

    public static final int ADMISSION_REJECTED = 0;
    public static final int ADMISSION_RESERVED = 1;
    public static final int ADMISSION_ALREADY_ACTIVE = 2;
    public static final int ADMISSION_PENDING = 3;

    public static final int DELETE_STARTED = 0;
    public static final int DELETE_IN_PROGRESS = 1;
    public static final int DELETE_ALREADY_DELETED = 2;
    public static final int DELETE_NOT_FOUND = 3;

    private static final ConcurrentHashMap<String, Object> FILE_LOCKS =
            new ConcurrentHashMap<>();

    private final File mFile;
    private final Storage mStorage;
    private final Object mLock;
    private State mState;
    private boolean mInitialized;

    public UserRegistryStore(File file) {
        this(file, new AtomicFileStorage());
    }

    UserRegistryStore(File file, Storage storage) {
        if (file == null) {
            throw new IllegalArgumentException("registry file is null");
        }
        if (storage == null) {
            throw new IllegalArgumentException("registry storage is null");
        }
        mFile = file;
        mStorage = storage;
        String key = file.getAbsolutePath();
        Object lock = FILE_LOCKS.get(key);
        if (lock == null) {
            Object candidate = new Object();
            Object existing = FILE_LOCKS.putIfAbsent(key, candidate);
            lock = existing == null ? candidate : existing;
        }
        mLock = lock;
    }

    /**
     * Loads a valid registry or atomically creates it from verified legacy
     * user records and numeric user-directory evidence. Existing PROVISIONING
     * records are promoted only when the exact legacy user record exists.
     *
     * A corrupt/unknown registry is an error. It is never reset or reseeded.
     */
    public void loadOrMigrate(Collection<Integer> legacyUserIds,
                              Collection<Integer> discoveredDirectoryIds) throws IOException {
        synchronized (mLock) {
            byte[] existing = mStorage.read(mFile);
            if (existing == null) {
                State migrated = new State();
                if (legacyUserIds != null) {
                    for (Integer id : legacyUserIds) {
                        if (id == null || id < 0) {
                            continue;
                        }
                        migrated.highWaterUserId = Math.max(migrated.highWaterUserId, id);
                        long now = System.currentTimeMillis();
                        migrated.records.put(id, new UserRecord(
                                id, BUserLifecycleState.ACTIVE, 0L, now, now,
                                BUserDeletionResult.STAGE_NONE, false, null,
                                Collections.<String>emptyList(),
                                Collections.<String>emptyList()));
                    }
                }
                if (discoveredDirectoryIds != null) {
                    for (Integer id : discoveredDirectoryIds) {
                        if (id != null && id >= 0) {
                            migrated.highWaterUserId = Math.max(migrated.highWaterUserId, id);
                        }
                    }
                }
                validateState(migrated);
                mStorage.writeAtomically(mFile, encode(migrated));
                mState = migrated;
                mInitialized = true;
                return;
            }

            State loaded = decode(existing);
            boolean changed = false;
            final int previouslyRecordedHighWater = loaded.highWaterUserId;

            // Preserve IDs admitted by an older app build after the first
            // registry migration. A verified user.conf record above the
            // current high-water mark is authoritative evidence of an
            // existing legacy identity; directory evidence only burns the ID
            // and never creates an ACTIVE user record.
            if (legacyUserIds != null) {
                for (Integer id : legacyUserIds) {
                    if (id == null || id < 0) {
                        continue;
                    }
                    UserRecord record = loaded.records.get(id);
                    if (record != null
                            && record.lifecycleCode == BUserLifecycleState.PROVISIONING) {
                        loaded.records.put(id, record.withLifecycle(
                                BUserLifecycleState.ACTIVE));
                        changed = true;
                    } else if (record == null && id > previouslyRecordedHighWater) {
                        long now = System.currentTimeMillis();
                        loaded.highWaterUserId = Math.max(loaded.highWaterUserId, id);
                        loaded.records.put(id, new UserRecord(
                                id, BUserLifecycleState.ACTIVE, 0L, now, now,
                                BUserDeletionResult.STAGE_NONE, false, null,
                                Collections.<String>emptyList(),
                                Collections.<String>emptyList()));
                        changed = true;
                    }
                }
            }
            if (discoveredDirectoryIds != null) {
                for (Integer id : discoveredDirectoryIds) {
                    if (id != null && id > loaded.highWaterUserId) {
                        loaded.highWaterUserId = id;
                        changed = true;
                    }
                }
            }
            if (changed) {
                validateState(loaded);
                mStorage.writeAtomically(mFile, encode(loaded));
            }
            mState = loaded;
            mInitialized = true;
        }
    }

    /**
     * Durably consumes the next monotonic ID before returning it.
     * Gaps after a crash or failed provisioning are intentional.
     */
    public int reserveNextUserId() throws IOException {
        synchronized (mLock) {
            State state = refreshLocked();
            if (state.highWaterUserId == Integer.MAX_VALUE) {
                throw new IOException("virtual user ID space exhausted");
            }
            int nextId = state.highWaterUserId + 1;
            State changed = state.copy();
            changed.highWaterUserId = nextId;
            long now = System.currentTimeMillis();
            changed.records.put(nextId, new UserRecord(
                    nextId, BUserLifecycleState.PROVISIONING, 0L, now, now,
                    BUserDeletionResult.STAGE_NONE, false, null,
                    Collections.<String>emptyList(),
                    Collections.<String>emptyList()));
            commitLocked(changed);
            return nextId;
        }
    }

    /**
     * Explicit-ID admission is monotonic. An ID already at/below high-water
     * but absent from the registry is considered consumed/unknown and rejected.
     */
    public int reserveExplicitUserId(int userId) throws IOException {
        synchronized (mLock) {
            State state = refreshLocked();
            if (userId < 0) {
                return ADMISSION_REJECTED;
            }
            UserRecord current = state.records.get(userId);
            if (current != null) {
                if (current.lifecycleCode == BUserLifecycleState.ACTIVE) {
                    return ADMISSION_ALREADY_ACTIVE;
                }
                if (current.lifecycleCode == BUserLifecycleState.PROVISIONING) {
                    return ADMISSION_PENDING;
                }
                return ADMISSION_REJECTED;
            }
            if (userId <= state.highWaterUserId) {
                return ADMISSION_REJECTED;
            }
            State changed = state.copy();
            changed.highWaterUserId = userId;
            long now = System.currentTimeMillis();
            changed.records.put(userId, new UserRecord(
                    userId, BUserLifecycleState.PROVISIONING, 0L, now, now,
                    BUserDeletionResult.STAGE_NONE, false, null,
                    Collections.<String>emptyList(),
                    Collections.<String>emptyList()));
            commitLocked(changed);
            return ADMISSION_RESERVED;
        }
    }

    /** Promotes only a durably reserved ID. */
    public boolean markUserActive(int userId) throws IOException {
        synchronized (mLock) {
            State state = refreshLocked();
            UserRecord current = state.records.get(userId);
            if (current == null) {
                return false;
            }
            if (current.lifecycleCode == BUserLifecycleState.ACTIVE) {
                return true;
            }
            if (current.lifecycleCode != BUserLifecycleState.PROVISIONING) {
                return false;
            }
            State changed = state.copy();
            changed.records.put(userId, current.withLifecycle(BUserLifecycleState.ACTIVE));
            commitLocked(changed);
            return true;
        }
    }

    public boolean isUserActive(int userId) throws IOException {
        synchronized (mLock) {
            UserRecord record = cachedStateLocked().records.get(userId);
            return record != null && record.lifecycleCode == BUserLifecycleState.ACTIVE;
        }
    }

    /**
     * Re-reads the durable registry before an admission-recovery decision.
     * Cached lifecycle state is insufficient after a journal I/O exception.
     */
    public boolean isUserActiveFromStorage(int userId) throws IOException {
        synchronized (mLock) {
            State persisted = refreshLocked();
            UserRecord record = persisted.records.get(userId);
            return record != null
                    && record.lifecycleCode == BUserLifecycleState.ACTIVE;
        }
    }

    public boolean isUserDeletionInProgress(int userId) throws IOException {
        synchronized (mLock) {
            UserRecord record = cachedStateLocked().records.get(userId);
            return record != null
                    && record.lifecycleCode == BUserLifecycleState.DELETING;
        }
    }

    public int getHighWaterUserId() throws IOException {
        synchronized (mLock) {
            return cachedStateLocked().highWaterUserId;
        }
    }

    public UserRecordSnapshot getRecord(int userId) throws IOException {
        synchronized (mLock) {
            UserRecord record = cachedStateLocked().records.get(userId);
            return record == null ? null : new UserRecordSnapshot(record);
        }
    }

    public List<Integer> getActiveUserIds() throws IOException {
        synchronized (mLock) {
            State state = cachedStateLocked();
            List<Integer> result = new ArrayList<>();
            for (UserRecord record : state.records.values()) {
                if (record.lifecycleCode == BUserLifecycleState.ACTIVE) {
                    result.add(record.userId);
                }
            }
            Collections.sort(result);
            return result;
        }
    }

    /**
     * Creates or resumes a durable deletion journal entry. This method does
     * not perform cleanup and cannot report SUCCESS.
     */
    public DeletionOperation beginDeletion(int userId) throws IOException {
        synchronized (mLock) {
            State state = refreshLocked();
            UserRecord current = state.records.get(userId);
            if (current == null) {
                return new DeletionOperation(DELETE_NOT_FOUND, 0L,
                        BUserDeletionResult.STAGE_NONE, false, null,
                        Collections.<String>emptyList());
            }
            if (current.lifecycleCode == BUserLifecycleState.DELETED) {
                return new DeletionOperation(DELETE_ALREADY_DELETED,
                        current.operationId, current.completedStage, false,
                        current.errorCode, current.failedComponents);
            }
            if (current.lifecycleCode == BUserLifecycleState.DELETING) {
                return new DeletionOperation(DELETE_IN_PROGRESS,
                        current.operationId, current.completedStage,
                        current.retryable, current.errorCode,
                        current.failedComponents);
            }
            if (current.lifecycleCode != BUserLifecycleState.ACTIVE
                    && current.lifecycleCode != BUserLifecycleState.DELETE_FAILED_RETRYABLE) {
                return new DeletionOperation(DELETE_NOT_FOUND, 0L,
                        BUserDeletionResult.STAGE_NONE, false, null,
                        Collections.<String>emptyList());
            }

            State changed = state.copy();
            UserRecord next;
            if (current.lifecycleCode == BUserLifecycleState.ACTIVE) {
                if (changed.nextDeletionOperationId == Long.MAX_VALUE) {
                    throw new IOException("deletion operation sequence exhausted");
                }
                long operationId = changed.nextDeletionOperationId++;
                next = new UserRecord(userId, BUserLifecycleState.DELETING,
                        operationId, current.createdAtMillis, System.currentTimeMillis(),
                        BUserDeletionResult.STAGE_IDENTITY_RESERVED, false, null,
                        Collections.<String>emptyList(), current.failureHistory);
            } else {
                // Retry the same durable operation while preserving its prior
                // failure details and the highest completed stage.
                next = current.withLifecycle(BUserLifecycleState.DELETING);
            }
            changed.records.put(userId, next);
            commitLocked(changed);
            return new DeletionOperation(DELETE_STARTED, next.operationId,
                    next.completedStage, next.retryable, next.errorCode,
                    next.failedComponents);
        }
    }

    public boolean updateDeletionProgress(int userId, long operationId,
                                          int completedStage) throws IOException {
        if (completedStage < BUserDeletionResult.STAGE_NONE
                || completedStage > BUserDeletionResult.STAGE_VERIFIED) {
            throw new IllegalArgumentException("invalid completed deletion stage");
        }
        synchronized (mLock) {
            State state = refreshLocked();
            UserRecord current = state.records.get(userId);
            if (current == null
                    || current.lifecycleCode != BUserLifecycleState.DELETING
                    || current.operationId != operationId
                    || completedStage < current.completedStage) {
                return false;
            }
            State changed = state.copy();
            changed.records.put(userId, current.withProgress(completedStage));
            commitLocked(changed);
            return true;
        }
    }

    public boolean markDeletionRetryable(int userId, long operationId,
                                         int completedStage, String errorCode,
                                         List<String> failedComponents) throws IOException {
        validateBoundedString(errorCode, MAX_ERROR_CODE_BYTES, false);
        if (errorCode.isEmpty()) {
            throw new IllegalArgumentException("errorCode must not be empty");
        }
        validateFailedComponents(failedComponents);
        if (completedStage < BUserDeletionResult.STAGE_NONE
                || completedStage >= BUserDeletionResult.STAGE_VERIFIED) {
            throw new IllegalArgumentException(
                    "retryable deletion cannot claim VERIFIED completion");
        }
        synchronized (mLock) {
            State state = refreshLocked();
            UserRecord current = state.records.get(userId);
            if (current == null
                    || current.lifecycleCode != BUserLifecycleState.DELETING
                    || current.operationId != operationId
                    || completedStage < current.completedStage) {
                return false;
            }
            State changed = state.copy();
            List<String> history = new ArrayList<>(current.failureHistory);
            if (failedComponents.isEmpty()) {
                history.add(errorCode);
            } else {
                for (String component : failedComponents) {
                    history.add(formatFailureHistoryEntry(errorCode, component));
                }
            }
            while (history.size() > MAX_FAILURE_HISTORY) {
                history.remove(0);
            }
            changed.records.put(userId, new UserRecord(userId,
                    BUserLifecycleState.DELETE_FAILED_RETRYABLE, operationId,
                    current.createdAtMillis, System.currentTimeMillis(),
                    completedStage, true, errorCode,
                    immutableStringCopy(failedComponents), history));
            commitLocked(changed);
            return true;
        }
    }

    /**
     * Finalization is intentionally strict: the coordinator must have verified
     * every required postcondition and persisted STAGE_VERIFIED first.
     */
    public boolean markDeletedAfterVerification(int userId, long operationId) throws IOException {
        synchronized (mLock) {
            State state = refreshLocked();
            UserRecord current = state.records.get(userId);
            if (current == null
                    || current.lifecycleCode != BUserLifecycleState.DELETING
                    || current.operationId != operationId
                    || current.completedStage != BUserDeletionResult.STAGE_VERIFIED
                    || current.retryable) {
                return false;
            }
            State changed = state.copy();
            changed.records.put(userId, new UserRecord(userId,
                    BUserLifecycleState.DELETED, operationId,
                    current.createdAtMillis, System.currentTimeMillis(),
                    BUserDeletionResult.STAGE_VERIFIED, false, null,
                    Collections.<String>emptyList(), current.failureHistory));
            commitLocked(changed);
            return true;
        }
    }

    private State cachedStateLocked() throws IOException {
        if (!mInitialized || mState == null) {
            throw new IOException("user registry has not been initialized");
        }
        return mState;
    }

    private State refreshLocked() throws IOException {
        if (!mInitialized) {
            throw new IOException("user registry has not been initialized");
        }
        byte[] bytes = mStorage.read(mFile);
        if (bytes == null) {
            throw new IOException("initialized user registry file is missing");
        }
        mState = decode(bytes);
        return mState;
    }

    private void commitLocked(State state) throws IOException {
        validateState(state);
        mStorage.writeAtomically(mFile, encode(state));
        mState = state;
    }

    private static byte[] encode(State state) throws IOException {
        validateState(state);
        ByteArrayOutputStream payloadBytes = new ByteArrayOutputStream();
        DataOutputStream payload = new DataOutputStream(payloadBytes);
        payload.writeInt(state.highWaterUserId);
        payload.writeLong(state.nextDeletionOperationId);

        List<UserRecord> records = new ArrayList<>(state.records.values());
        Collections.sort(records, new Comparator<UserRecord>() {
            @Override
            public int compare(UserRecord left, UserRecord right) {
                return Integer.compare(left.userId, right.userId);
            }
        });
        payload.writeInt(records.size());
        for (UserRecord record : records) {
            payload.writeInt(record.userId);
            payload.writeInt(record.lifecycleCode);
            payload.writeLong(record.operationId);
            payload.writeLong(record.createdAtMillis);
            payload.writeLong(record.updatedAtMillis);
            payload.writeInt(record.completedStage);
            payload.writeInt(record.retryable ? 1 : 0);
            writeBoundedString(payload, record.errorCode, MAX_ERROR_CODE_BYTES, true);
            payload.writeInt(record.failedComponents.size());
            for (String component : record.failedComponents) {
                writeBoundedString(payload, component,
                        MAX_FAILED_COMPONENT_BYTES, false);
            }
            payload.writeInt(record.failureHistory.size());
            for (String failure : record.failureHistory) {
                writeBoundedString(payload, failure,
                        MAX_FAILED_COMPONENT_BYTES, false);
            }
        }
        payload.flush();
        byte[] payloadArray = payloadBytes.toByteArray();
        if (payloadArray.length > MAX_FILE_BYTES - 20) {
            throw new IOException("user registry payload exceeds limit");
        }

        CRC32 crc = new CRC32();
        crc.update(payloadArray);
        ByteArrayOutputStream outputBytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(outputBytes);
        output.writeInt(MAGIC);
        output.writeInt(SCHEMA_VERSION);
        output.writeInt(payloadArray.length);
        output.writeLong(crc.getValue());
        output.write(payloadArray);
        output.flush();
        return outputBytes.toByteArray();
    }

    private static State decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 20 || bytes.length > MAX_FILE_BYTES) {
            throw new IOException("invalid user registry file size");
        }
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes));
        int magic = input.readInt();
        int version = input.readInt();
        int payloadLength = input.readInt();
        long expectedCrc = input.readLong();
        if (magic != MAGIC) {
            throw new IOException("user registry magic mismatch");
        }
        if (version != SCHEMA_VERSION) {
            throw new IOException("unsupported user registry schema version: " + version);
        }
        if (payloadLength < 0 || payloadLength != bytes.length - 20) {
            throw new IOException("user registry payload length mismatch");
        }
        byte[] payloadBytes = new byte[payloadLength];
        input.readFully(payloadBytes);
        if (input.available() != 0) {
            throw new IOException("trailing bytes in user registry file");
        }
        CRC32 crc = new CRC32();
        crc.update(payloadBytes);
        if (crc.getValue() != expectedCrc) {
            throw new IOException("user registry checksum mismatch");
        }

        DataInputStream payload = new DataInputStream(new ByteArrayInputStream(payloadBytes));
        State state = new State();
        state.highWaterUserId = payload.readInt();
        state.nextDeletionOperationId = payload.readLong();
        int count = payload.readInt();
        if (count < 0 || count > MAX_RECORDS) {
            throw new IOException("invalid user registry record count");
        }
        for (int i = 0; i < count; i++) {
            int userId = payload.readInt();
            int lifecycleCode = payload.readInt();
            long operationId = payload.readLong();
            long createdAtMillis = payload.readLong();
            long updatedAtMillis = payload.readLong();
            int completedStage = payload.readInt();
            int retryFlag = payload.readInt();
            if (retryFlag != 0 && retryFlag != 1) {
                throw new IOException("invalid retryable flag");
            }
            String errorCode = readBoundedString(payload, MAX_ERROR_CODE_BYTES, true);
            int failedCount = payload.readInt();
            if (failedCount < 0 || failedCount > MAX_FAILED_COMPONENTS) {
                throw new IOException("invalid failed component count");
            }
            List<String> failed = new ArrayList<>();
            for (int j = 0; j < failedCount; j++) {
                failed.add(readBoundedString(payload,
                        MAX_FAILED_COMPONENT_BYTES, false));
            }
            int historyCount = payload.readInt();
            if (historyCount < 0 || historyCount > MAX_FAILURE_HISTORY) {
                throw new IOException("invalid failure history count");
            }
            List<String> history = new ArrayList<>();
            for (int j = 0; j < historyCount; j++) {
                history.add(readBoundedString(payload,
                        MAX_FAILED_COMPONENT_BYTES, false));
            }
            UserRecord record = new UserRecord(userId, lifecycleCode,
                    operationId, createdAtMillis, updatedAtMillis,
                    completedStage, retryFlag == 1, errorCode, failed, history);
            if (state.records.put(userId, record) != null) {
                throw new IOException("duplicate user registry ID: " + userId);
            }
        }
        if (payload.available() != 0) {
            throw new IOException("trailing bytes in user registry payload");
        }
        validateState(state);
        return state;
    }

    private static void validateState(State state) throws IOException {
        if (state.highWaterUserId < -1) {
            throw new IOException("invalid user registry high-water mark");
        }
        if (state.nextDeletionOperationId < 1L) {
            throw new IOException("invalid deletion operation sequence");
        }
        if (state.records.size() > MAX_RECORDS) {
            throw new IOException("too many user registry records");
        }
        long highestDeletionOperationId = 0L;
        for (Map.Entry<Integer, UserRecord> entry : state.records.entrySet()) {
            UserRecord record = entry.getValue();
            if (record == null || entry.getKey() != record.userId
                    || record.userId < 0
                    || record.userId > state.highWaterUserId) {
                throw new IOException("invalid user registry identity record");
            }
            int code = record.lifecycleCode;
            if (code < BUserLifecycleState.PROVISIONING
                    || code > BUserLifecycleState.DELETED) {
                throw new IOException("unknown user lifecycle code: " + code);
            }
            if (record.operationId < 0L
                    || record.createdAtMillis < 0L || record.updatedAtMillis < 0L
                    || record.completedStage < BUserDeletionResult.STAGE_NONE
                    || record.completedStage > BUserDeletionResult.STAGE_VERIFIED) {
                throw new IOException("invalid user registry operation metadata");
            }
            if (record.lifecycleCode == BUserLifecycleState.PROVISIONING
                    || record.lifecycleCode == BUserLifecycleState.ACTIVE) {
                if (record.operationId != 0L
                        || record.completedStage != BUserDeletionResult.STAGE_NONE
                        || record.retryable) {
                    throw new IOException("invalid non-deletion lifecycle metadata");
                }
            } else if (record.operationId < 1L) {
                throw new IOException("deletion record is missing operation ID");
            } else {
                highestDeletionOperationId = Math.max(
                        highestDeletionOperationId, record.operationId);
            }
            if (record.lifecycleCode == BUserLifecycleState.DELETING && record.retryable) {
                throw new IOException("DELETING record cannot be marked retryable");
            }
            if (record.lifecycleCode == BUserLifecycleState.DELETE_FAILED_RETRYABLE
                    && (!record.retryable || record.errorCode == null
                    || record.errorCode.isEmpty()
                    || record.completedStage >= BUserDeletionResult.STAGE_VERIFIED)) {
                throw new IOException(
                        "retryable deletion record has invalid failure details or verified stage");
            }
            if (record.lifecycleCode == BUserLifecycleState.DELETED
                    && (record.completedStage != BUserDeletionResult.STAGE_VERIFIED
                    || record.retryable)) {
                throw new IOException("deleted user lacks verified completion");
            }
            validateBoundedString(record.errorCode, MAX_ERROR_CODE_BYTES, true);
            validateFailedComponents(record.failedComponents);
            validateFailureHistory(record.failureHistory);
        }
        if (state.nextDeletionOperationId <= highestDeletionOperationId) {
            throw new IOException("next deletion operation ID is not monotonic");
        }
    }

    private static void writeBoundedString(DataOutputStream output, String value,
                                           int maxBytes, boolean nullable) throws IOException {
        if (value == null) {
            if (!nullable) {
                throw new IOException("non-null registry string is null");
            }
            output.writeInt(-1);
            return;
        }
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > maxBytes) {
            throw new IOException("registry string exceeds byte limit");
        }
        output.writeInt(encoded.length);
        output.write(encoded);
    }

    private static String readBoundedString(DataInputStream input, int maxBytes,
                                            boolean nullable) throws IOException {
        int length = input.readInt();
        if (length == -1 && nullable) {
            return null;
        }
        if (length < 0 || length > maxBytes) {
            throw new IOException("invalid registry string length");
        }
        byte[] encoded = new byte[length];
        input.readFully(encoded);
        return new String(encoded, StandardCharsets.UTF_8);
    }

    private static void validateBoundedString(String value, int maxBytes,
                                              boolean nullable) throws IOException {
        if (value == null) {
            if (!nullable) {
                throw new IOException("registry string cannot be null");
            }
            return;
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IOException("registry string exceeds byte limit");
        }
    }

    private static void validateFailedComponents(List<String> values) throws IOException {
        if (values == null || values.size() > MAX_FAILED_COMPONENTS) {
            throw new IOException("invalid failed component list");
        }
        for (String value : values) {
            validateBoundedString(value, MAX_FAILED_COMPONENT_BYTES, false);
        }
    }

    private static void validateFailureHistory(List<String> values) throws IOException {
        if (values == null || values.size() > MAX_FAILURE_HISTORY) {
            throw new IOException("invalid failure history");
        }
        for (String value : values) {
            validateBoundedString(value, MAX_FAILED_COMPONENT_BYTES, false);
        }
    }

    private static String formatFailureHistoryEntry(String errorCode, String component) {
        String prefix = errorCode + "|";
        int used = prefix.getBytes(StandardCharsets.UTF_8).length;
        int budget = MAX_FAILED_COMPONENT_BYTES - used;
        StringBuilder result = new StringBuilder(prefix);
        int written = 0;
        for (int offset = 0; offset < component.length();) {
            int codePoint = component.codePointAt(offset);
            String part = new String(Character.toChars(codePoint));
            int bytes = part.getBytes(StandardCharsets.UTF_8).length;
            if (written + bytes > budget) {
                break;
            }
            result.append(part);
            written += bytes;
            offset += Character.charCount(codePoint);
        }
        return result.toString();
    }

    private static List<String> immutableStringCopy(List<String> values) {
        if (values == null || values.isEmpty()) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(values));
    }

    interface Storage {
        byte[] read(File file) throws IOException;
        void writeAtomically(File file, byte[] bytes) throws IOException;
    }

    private static final class AtomicFileStorage implements Storage {
        @Override
        public byte[] read(File file) throws IOException {
            File backup = new File(file.getPath() + ".bak");
            if (!file.exists() && !backup.exists()) {
                return null;
            }
            AtomicFile atomicFile = new AtomicFile(file);
            try (InputStream input = atomicFile.openRead();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (output.size() + read > MAX_FILE_BYTES) {
                        throw new IOException("user registry file exceeds size limit");
                    }
                    output.write(buffer, 0, read);
                }
                return output.toByteArray();
            }
        }

        @Override
        public void writeAtomically(File file, byte[] bytes) throws IOException {
            File parent = file.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()
                    && !parent.isDirectory()) {
                throw new IOException("cannot create user registry directory");
            }
            AtomicFile atomicFile = new AtomicFile(file);
            FileOutputStream output = null;
            try {
                output = atomicFile.startWrite();
                output.write(bytes);
                output.flush();
                atomicFile.finishWrite(output);
            } catch (IOException e) {
                if (output != null) {
                    atomicFile.failWrite(output);
                }
                throw e;
            }
        }
    }

    private static final class State {
        int highWaterUserId = -1;
        long nextDeletionOperationId = 1L;
        final Map<Integer, UserRecord> records = new HashMap<>();

        State copy() {
            State copy = new State();
            copy.highWaterUserId = highWaterUserId;
            copy.nextDeletionOperationId = nextDeletionOperationId;
            copy.records.putAll(records);
            return copy;
        }
    }

    private static final class UserRecord {
        final int userId;
        final int lifecycleCode;
        final long operationId;
        final long createdAtMillis;
        final long updatedAtMillis;
        final int completedStage;
        final boolean retryable;
        final String errorCode;
        final List<String> failedComponents;
        final List<String> failureHistory;

        UserRecord(int userId, int lifecycleCode, long operationId,
                   long createdAtMillis, long updatedAtMillis,
                   int completedStage, boolean retryable, String errorCode,
                   List<String> failedComponents, List<String> failureHistory) {
            this.userId = userId;
            this.lifecycleCode = lifecycleCode;
            this.operationId = operationId;
            this.createdAtMillis = createdAtMillis;
            this.updatedAtMillis = updatedAtMillis;
            this.completedStage = completedStage;
            this.retryable = retryable;
            this.errorCode = errorCode;
            this.failedComponents = immutableStringCopy(failedComponents);
            this.failureHistory = immutableStringCopy(failureHistory);
        }

        UserRecord withLifecycle(int code) {
            return new UserRecord(userId, code, operationId, createdAtMillis,
                    System.currentTimeMillis(), completedStage, false,
                    errorCode, failedComponents, failureHistory);
        }

        UserRecord withProgress(int stage) {
            return new UserRecord(userId, lifecycleCode, operationId,
                    createdAtMillis, System.currentTimeMillis(), stage,
                    retryable, errorCode, failedComponents, failureHistory);
        }
    }

    public static final class UserRecordSnapshot {
        public final int userId;
        public final int lifecycleCode;
        public final long operationId;
        public final long createdAtMillis;
        public final long updatedAtMillis;
        public final int completedStage;
        public final boolean retryable;
        public final String errorCode;
        public final List<String> failedComponents;
        public final List<String> failureHistory;

        UserRecordSnapshot(UserRecord record) {
            userId = record.userId;
            lifecycleCode = record.lifecycleCode;
            operationId = record.operationId;
            createdAtMillis = record.createdAtMillis;
            updatedAtMillis = record.updatedAtMillis;
            completedStage = record.completedStage;
            retryable = record.retryable;
            errorCode = record.errorCode;
            failedComponents = immutableStringCopy(record.failedComponents);
            failureHistory = immutableStringCopy(record.failureHistory);
        }
    }

    public static final class DeletionOperation {
        public final int result;
        public final long operationId;
        public final int completedStage;
        public final boolean retryable;
        public final String errorCode;
        public final List<String> failedComponents;

        DeletionOperation(int result, long operationId, int completedStage,
                          boolean retryable, String errorCode,
                          List<String> failedComponents) {
            this.result = result;
            this.operationId = operationId;
            this.completedStage = completedStage;
            this.retryable = retryable;
            this.errorCode = errorCode;
            this.failedComponents = immutableStringCopy(failedComponents);
        }
    }
}
