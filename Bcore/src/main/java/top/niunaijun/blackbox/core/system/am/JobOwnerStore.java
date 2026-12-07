package top.niunaijun.blackbox.core.system.am;

import androidx.core.util.AtomicFile;

import top.niunaijun.blackbox.proxy.ProxyManifest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;

/**
 * Durable owner ledger for virtual JobScheduler records.
 *
 * This class only persists ownership and proxy-slot reservations. It does not
 * call JobScheduler, launch services or declare a Job scheduled/cancelled.
 * Callers must supply independent host Scheduler readback before promoting
 * or removing entries.
 */
public final class JobOwnerStore {
    private static final int MAGIC = 0x56564A4F; // "VVJO"
    private static final int SCHEMA_VERSION = 1;
    private static final int HEADER_BYTES = 20;
    private static final int MAX_FILE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_RECORDS = 10000;
    private static final int MAX_IDENTITY_BYTES = 1024;
    private static final int MIN_HOST_JOB_ID = 1_000_000_000;
    private static final int MAX_HOST_JOB_ID = Integer.MAX_VALUE;
    private static final int MAX_PROXY_BPID = ProxyManifest.FREE_COUNT;

    public static final int STATE_RESERVED = 1;
    public static final int STATE_ACTIVE = 2;
    public static final int STATE_CANCEL_PENDING = 3;

    private static final ConcurrentHashMap<String, Object> FILE_LOCKS =
            new ConcurrentHashMap<>();

    private final File mFile;
    private final Storage mStorage;
    private final Object mLock;

    public JobOwnerStore(File file) {
        this(file, new AtomicFileStorage());
    }

    JobOwnerStore(File file, Storage storage) {
        if (file == null || storage == null) {
            throw new IllegalArgumentException("Job owner store file/storage is null");
        }
        mFile = file;
        mStorage = storage;
        String path = file.getAbsolutePath();
        Object candidate = new Object();
        Object existing = FILE_LOCKS.putIfAbsent(path, candidate);
        mLock = existing == null ? candidate : existing;
    }

    /**
     * Reserves a globally unique host job ID and exact proxy process slot.
     *
     * The external occupied IDs must be obtained from the host JobScheduler
     * pending-job snapshot. The ledger is not authoritative for host-side IDs.
     * The new entry remains RESERVED until host scheduling is independently
     * read back and markHostScheduled(..., true) is called.
     */
    public JobEntry reserveJob(Owner owner, int proxyBpid,
                               Set<Integer> externallyOccupiedHostIds)
            throws IOException {
        validateOwner(owner);
        validateBpid(proxyBpid);
        if (externallyOccupiedHostIds == null) {
            throw new IOException("Host pending-job ID snapshot is required");
        }
        Set<Integer> external = new HashSet<>(externallyOccupiedHostIds);

        synchronized (mLock) {
            State current = readStateLocked();
            if (current.entries.size() >= MAX_RECORDS) {
                throw new IOException("Job owner registry record limit reached");
            }
            if (findByOwner(current, owner) != null) {
                throw new IOException("Virtual job owner key is already registered");
            }

            long slotGeneration = findOrReserveSlotGeneration(
                    current, owner, proxyBpid);
            Set<Integer> occupied = new HashSet<>(external);
            occupied.addAll(current.entries.keySet());
            Allocation allocation = allocateHostJobId(
                    current.nextHostJobId, occupied);

            State changed = current.copy();
            changed.nextHostJobId = allocation.nextHostJobId;
            if (slotGeneration == current.nextSlotLeaseGeneration) {
                if (current.nextSlotLeaseGeneration == Long.MAX_VALUE) {
                    throw new IOException("Job proxy slot lease generation exhausted");
                }
                changed.nextSlotLeaseGeneration = current.nextSlotLeaseGeneration + 1L;
            }
            JobEntry entry = new JobEntry(owner, allocation.hostJobId,
                    proxyBpid, slotGeneration, STATE_RESERVED);
            if (changed.entries.put(entry.hostJobId, entry) != null) {
                throw new IOException("Allocated duplicate host job ID");
            }
            commitLocked(changed);
            return entry;
        }
    }

    /**
     * Promotes a reservation only after the caller has independently confirmed
     * both the host schedule result and matching host pending-job readback.
     */
    public boolean markHostScheduled(int hostJobId,
                                     boolean hostScheduleReadbackVerified)
            throws IOException {
        if (!hostScheduleReadbackVerified) {
            return false;
        }
        synchronized (mLock) {
            State current = readStateLocked();
            JobEntry existing = current.entries.get(hostJobId);
            if (existing == null || existing.state != STATE_RESERVED) {
                return false;
            }
            State changed = current.copy();
            changed.entries.put(hostJobId, existing.withState(STATE_ACTIVE));
            commitLocked(changed);
            return true;
        }
    }

    /**
     * Rolls back a failed initial schedule only after independent host-side
     * absence proof. Uncertain reservations retain their proxy slot lease.
     */
    public boolean rollbackUnscheduled(int hostJobId,
                                       boolean hostAbsenceVerified)
            throws IOException {
        if (!hostAbsenceVerified) {
            return false;
        }
        synchronized (mLock) {
            State current = readStateLocked();
            JobEntry existing = current.entries.get(hostJobId);
            if (existing == null) {
                return true;
            }
            if (existing.state != STATE_RESERVED) {
                return false;
            }
            State changed = current.copy();
            changed.entries.remove(hostJobId);
            commitLocked(changed);
            return true;
        }
    }

    /** Retains the mapping and slot reservation while cancellation is pending. */
    public boolean markCancelPending(int hostJobId) throws IOException {
        synchronized (mLock) {
            State current = readStateLocked();
            JobEntry existing = current.entries.get(hostJobId);
            if (existing == null) {
                return false;
            }
            if (existing.state == STATE_CANCEL_PENDING) {
                return true;
            }
            State changed = current.copy();
            changed.entries.put(hostJobId,
                    existing.withState(STATE_CANCEL_PENDING));
            commitLocked(changed);
            return true;
        }
    }

    /**
     * Removes one mapping only after independent host pending-job absence proof.
     * False/unknown readback preserves the entry and process-slot reservation.
     */
    public boolean removeAfterHostAbsence(int hostJobId,
                                          boolean hostAbsenceVerified)
            throws IOException {
        if (!hostAbsenceVerified) {
            return false;
        }
        synchronized (mLock) {
            State current = readStateLocked();
            if (!current.entries.containsKey(hostJobId)) {
                return true;
            }
            State changed = current.copy();
            changed.entries.remove(hostJobId);
            commitLocked(changed);
            return true;
        }
    }

    /**
     * Removes only one exact user's jobs, and only if every target host ID is
     * present in the caller's independently verified absent-ID set.
     * Sibling entries remain untouched. Repeating an already completed purge
     * is an idempotent success.
     */
    public boolean removeUserAfterHostAbsence(int virtualUserId,
                                              Set<Integer> verifiedAbsentHostIds)
            throws IOException {
        if (virtualUserId < 0 || verifiedAbsentHostIds == null) {
            return false;
        }
        Set<Integer> verified = new HashSet<>(verifiedAbsentHostIds);
        synchronized (mLock) {
            State current = readStateLocked();
            List<Integer> targetIds = new ArrayList<>();
            for (JobEntry entry : current.entries.values()) {
                if (entry.owner.virtualUserId == virtualUserId) {
                    targetIds.add(entry.hostJobId);
                }
            }
            if (!verified.containsAll(targetIds)) {
                return false;
            }
            if (targetIds.isEmpty()) {
                return true;
            }
            State changed = current.copy();
            for (Integer hostJobId : targetIds) {
                changed.entries.remove(hostJobId);
            }
            commitLocked(changed);
            for (JobEntry entry : readStateLocked().entries.values()) {
                if (entry.owner.virtualUserId == virtualUserId) {
                    throw new IOException("Target virtual user remains in Job owner registry");
                }
            }
            return true;
        }
    }

    public JobEntry findByHostJobId(int hostJobId) throws IOException {
        synchronized (mLock) {
            return readStateLocked().entries.get(hostJobId);
        }
    }

    public JobEntry findByOwner(Owner owner) throws IOException {
        validateOwner(owner);
        synchronized (mLock) {
            return findByOwner(readStateLocked(), owner);
        }
    }

    public List<JobEntry> loadAll() throws IOException {
        synchronized (mLock) {
            State state = readStateLocked();
            List<JobEntry> result = new ArrayList<>(state.entries.values());
            return Collections.unmodifiableList(result);
        }
    }

    public boolean isBpidReserved(int proxyBpid) throws IOException {
        validateBpid(proxyBpid);
        synchronized (mLock) {
            for (JobEntry entry : readStateLocked().entries.values()) {
                if (entry.proxyBpid == proxyBpid) {
                    return true;
                }
            }
            return false;
        }
    }

    private static long findOrReserveSlotGeneration(State state, Owner owner,
                                                     int proxyBpid)
            throws IOException {
        Long ownerGeneration = null;
        for (JobEntry entry : state.entries.values()) {
            if (entry.owner.sameProcessOwner(owner)) {
                if (entry.proxyBpid != proxyBpid) {
                    throw new IOException("Virtual process already owns a different proxy bpid");
                }
                if (ownerGeneration != null
                        && ownerGeneration.longValue() != entry.slotLeaseGeneration) {
                    throw new IOException("Inconsistent slot generation for virtual process");
                }
                ownerGeneration = entry.slotLeaseGeneration;
            }
            if (entry.proxyBpid == proxyBpid
                    && !entry.owner.sameProcessOwner(owner)) {
                throw new IOException("Proxy bpid is reserved by a different virtual process");
            }
        }
        if (ownerGeneration != null) {
            return ownerGeneration.longValue();
        }
        if (state.nextSlotLeaseGeneration <= 0L
                || state.nextSlotLeaseGeneration == Long.MAX_VALUE) {
            throw new IOException("Job proxy slot lease generation exhausted");
        }
        return state.nextSlotLeaseGeneration;
    }

    private static Allocation allocateHostJobId(int nextCandidate,
                                                Set<Integer> occupied)
            throws IOException {
        int candidate = nextCandidate;
        if (candidate < MIN_HOST_JOB_ID || candidate > MAX_HOST_JOB_ID) {
            candidate = MIN_HOST_JOB_ID;
        }
        // At most |occupied| consecutive IDs can be unavailable without
        // exhausting the entire range, so this bounded search cannot spin.
        long attempts = (long) occupied.size() + 1L;
        for (long i = 0; i < attempts; i++) {
            int following = candidate == MAX_HOST_JOB_ID
                    ? MIN_HOST_JOB_ID : candidate + 1;
            if (!occupied.contains(candidate)) {
                return new Allocation(candidate, following);
            }
            candidate = following;
        }
        throw new IOException("No free host JobScheduler ID in reserved range");
    }

    private static JobEntry findByOwner(State state, Owner owner) {
        for (JobEntry entry : state.entries.values()) {
            if (entry.owner.equals(owner)) {
                return entry;
            }
        }
        return null;
    }

    private State readStateLocked() throws IOException {
        byte[] bytes = mStorage.read(mFile);
        if (bytes == null) {
            return new State();
        }
        return decode(bytes);
    }

    private void commitLocked(State changed) throws IOException {
        validateState(changed);
        byte[] encoded = encode(changed);
        mStorage.writeAtomically(mFile, encoded);
        byte[] readback = mStorage.read(mFile);
        if (readback == null || !java.util.Arrays.equals(encoded, readback)) {
            throw new IOException("Job owner registry readback mismatch");
        }
        decode(readback);
    }

    private static byte[] encode(State state) throws IOException {
        validateState(state);
        ByteArrayOutputStream payloadBytes = new ByteArrayOutputStream();
        DataOutputStream payload = new DataOutputStream(payloadBytes);
        payload.writeInt(state.nextHostJobId);
        payload.writeLong(state.nextSlotLeaseGeneration);
        payload.writeInt(state.entries.size());

        List<JobEntry> entries = new ArrayList<>(state.entries.values());
        Collections.sort(entries, new Comparator<JobEntry>() {
            @Override
            public int compare(JobEntry left, JobEntry right) {
                return Integer.compare(left.hostJobId, right.hostJobId);
            }
        });
        for (JobEntry entry : entries) {
            writeString(payload, entry.owner.virtualPackageName);
            writeString(payload, entry.owner.processName);
            payload.writeInt(entry.owner.virtualUserId);
            payload.writeInt(entry.owner.originalJobId);
            payload.writeInt(entry.hostJobId);
            payload.writeInt(entry.proxyBpid);
            payload.writeLong(entry.slotLeaseGeneration);
            payload.writeInt(entry.state);
            if (payloadBytes.size() > MAX_FILE_BYTES - HEADER_BYTES) {
                throw new IOException("Job owner registry exceeds file size limit");
            }
        }
        payload.flush();
        byte[] rawPayload = payloadBytes.toByteArray();
        if (rawPayload.length > MAX_FILE_BYTES - HEADER_BYTES) {
            throw new IOException("Job owner registry payload exceeds file size limit");
        }

        CRC32 crc = new CRC32();
        crc.update(rawPayload);
        ByteArrayOutputStream resultBytes = new ByteArrayOutputStream();
        DataOutputStream result = new DataOutputStream(resultBytes);
        result.writeInt(MAGIC);
        result.writeInt(SCHEMA_VERSION);
        result.writeInt(rawPayload.length);
        result.writeLong(crc.getValue());
        result.write(rawPayload);
        result.flush();
        return resultBytes.toByteArray();
    }

    private static State decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < HEADER_BYTES || bytes.length > MAX_FILE_BYTES) {
            throw new IOException("Invalid Job owner registry file size");
        }
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes));
        int magic = input.readInt();
        int version = input.readInt();
        int payloadLength = input.readInt();
        long expectedCrc = input.readLong();
        if (magic != MAGIC) {
            throw new IOException("Job owner registry magic mismatch");
        }
        if (version != SCHEMA_VERSION) {
            throw new IOException("Unsupported Job owner registry version: " + version);
        }
        if (payloadLength < 16 || payloadLength != bytes.length - HEADER_BYTES) {
            throw new IOException("Job owner registry payload length mismatch");
        }
        byte[] payloadBytes = new byte[payloadLength];
        input.readFully(payloadBytes);
        if (input.available() != 0) {
            throw new IOException("Trailing bytes after Job owner registry payload");
        }
        CRC32 crc = new CRC32();
        crc.update(payloadBytes);
        if (crc.getValue() != expectedCrc) {
            throw new IOException("Job owner registry checksum mismatch");
        }

        DataInputStream payload = new DataInputStream(new ByteArrayInputStream(payloadBytes));
        State state = new State();
        state.nextHostJobId = payload.readInt();
        state.nextSlotLeaseGeneration = payload.readLong();
        int count = payload.readInt();
        if (count < 0 || count > MAX_RECORDS) {
            throw new IOException("Invalid Job owner registry record count");
        }
        for (int i = 0; i < count; i++) {
            String packageName = readString(payload);
            String processName = readString(payload);
            int userId = payload.readInt();
            int originalJobId = payload.readInt();
            int hostJobId = payload.readInt();
            int proxyBpid = payload.readInt();
            long generation = payload.readLong();
            int recordState = payload.readInt();
            Owner owner;
            try {
                owner = new Owner(userId, packageName, processName, originalJobId);
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid Job owner identity", e);
            }
            JobEntry entry = new JobEntry(owner, hostJobId, proxyBpid,
                    generation, recordState);
            if (state.entries.put(hostJobId, entry) != null) {
                throw new IOException("Duplicate host Job ID in owner registry");
            }
        }
        if (payload.available() != 0) {
            throw new IOException("Trailing bytes inside Job owner registry payload");
        }
        validateState(state);
        return state;
    }

    private static void validateState(State state) throws IOException {
        if (state == null || state.entries == null
                || state.entries.size() > MAX_RECORDS
                || state.nextHostJobId < MIN_HOST_JOB_ID
                || state.nextSlotLeaseGeneration <= 0L) {
            throw new IOException("Invalid Job owner registry state");
        }
        Set<Owner> owners = new HashSet<>();
        Map<Integer, SlotLease> slots = new HashMap<>();
        Map<ProcessOwnerKey, SlotLease> processOwners = new HashMap<>();
        long maxGeneration = 0L;
        for (Map.Entry<Integer, JobEntry> mapEntry : state.entries.entrySet()) {
            JobEntry entry = mapEntry.getValue();
            if (entry == null || mapEntry.getKey() == null
                    || mapEntry.getKey() != entry.hostJobId
                    || entry.hostJobId < MIN_HOST_JOB_ID
                    || entry.proxyBpid < 0 || entry.proxyBpid >= MAX_PROXY_BPID
                    || entry.slotLeaseGeneration <= 0L
                    || entry.state < STATE_RESERVED
                    || entry.state > STATE_CANCEL_PENDING) {
                throw new IOException("Invalid Job owner registry record");
            }
            validateOwner(entry.owner);
            if (!owners.add(entry.owner)) {
                throw new IOException("Duplicate virtual Job owner key");
            }
            SlotLease lease = slots.get(entry.proxyBpid);
            if (lease == null) {
                slots.put(entry.proxyBpid, new SlotLease(
                        entry.owner, entry.proxyBpid, entry.slotLeaseGeneration));
            } else if (!lease.owner.sameProcessOwner(entry.owner)
                    || lease.generation != entry.slotLeaseGeneration) {
                throw new IOException("Conflicting owners share a proxy process slot");
            }
            ProcessOwnerKey processOwnerKey = new ProcessOwnerKey(entry.owner);
            SlotLease processLease = processOwners.get(processOwnerKey);
            if (processLease == null) {
                processOwners.put(processOwnerKey, new SlotLease(
                        entry.owner, entry.proxyBpid, entry.slotLeaseGeneration));
            } else if (processLease.proxyBpid != entry.proxyBpid
                    || processLease.generation != entry.slotLeaseGeneration) {
                throw new IOException("One virtual process has conflicting proxy slot leases");
            }
            maxGeneration = Math.max(maxGeneration, entry.slotLeaseGeneration);
        }
        if (state.nextSlotLeaseGeneration <= maxGeneration) {
            throw new IOException("Next Job slot generation is not monotonic");
        }
    }

    private static void validateOwner(Owner owner) throws IOException {
        if (owner == null || owner.virtualUserId < 0 || owner.originalJobId < 0) {
            throw new IOException("Invalid virtual Job owner numeric identity");
        }
        validateIdentityString(owner.virtualPackageName, "packageName");
        validateIdentityString(owner.processName, "processName");
    }

    private static void validateIdentityString(String value, String label)
            throws IOException {
        if (value == null || value.trim().isEmpty()) {
            throw new IOException("Empty Job owner " + label);
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_IDENTITY_BYTES) {
            throw new IOException("Job owner " + label + " exceeds size limit");
        }
        if (!value.equals(new String(bytes, StandardCharsets.UTF_8))) {
            throw new IOException("Malformed Job owner " + label);
        }
    }

    private static void validateBpid(int proxyBpid) throws IOException {
        if (proxyBpid < 0 || proxyBpid >= MAX_PROXY_BPID) {
            throw new IOException("Invalid proxy bpid: " + proxyBpid);
        }
    }

    private static void writeString(DataOutputStream output, String value)
            throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 1 || bytes.length > MAX_IDENTITY_BYTES) {
            throw new IOException("Invalid Job owner string length");
        }
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static String readString(DataInputStream input) throws IOException {
        int length = input.readInt();
        if (length < 1 || length > MAX_IDENTITY_BYTES || length > input.available()) {
            throw new IOException("Invalid Job owner identity string length");
        }
        byte[] bytes = new byte[length];
        input.readFully(bytes);
        String value = new String(bytes, StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(bytes, value.getBytes(StandardCharsets.UTF_8))) {
            throw new IOException("Malformed UTF-8 in Job owner registry");
        }
        return value;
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
                        throw new IOException("Job owner registry exceeds file size limit");
                    }
                    output.write(buffer, 0, read);
                }
                return output.toByteArray();
            }
        }

        @Override
        public void writeAtomically(File file, byte[] bytes) throws IOException {
            File parent = file.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.exists()
                    && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException("Could not create Job owner registry directory");
            }
            AtomicFile atomicFile = new AtomicFile(file);
            FileOutputStream output = null;
            try {
                output = atomicFile.startWrite();
                output.write(bytes);
                output.flush();
                atomicFile.finishWrite(output);
                output = null;
            } catch (IOException e) {
                if (output != null) {
                    atomicFile.failWrite(output);
                }
                throw e;
            } finally {
                if (output != null) {
                    try {
                        output.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    static final class Owner {
        final int virtualUserId;
        final String virtualPackageName;
        final String processName;
        final int originalJobId;

        Owner(int virtualUserId, String virtualPackageName,
              String processName, int originalJobId) {
            if (virtualUserId < 0 || originalJobId < 0
                    || virtualPackageName == null || virtualPackageName.trim().isEmpty()
                    || processName == null || processName.trim().isEmpty()) {
                throw new IllegalArgumentException("Invalid virtual Job owner");
            }
            if (virtualPackageName.getBytes(StandardCharsets.UTF_8).length
                    > MAX_IDENTITY_BYTES
                    || processName.getBytes(StandardCharsets.UTF_8).length
                    > MAX_IDENTITY_BYTES) {
                throw new IllegalArgumentException("Virtual Job owner identity too long");
            }
            this.virtualUserId = virtualUserId;
            this.virtualPackageName = virtualPackageName;
            this.processName = processName;
            this.originalJobId = originalJobId;
        }

        boolean sameProcessOwner(Owner other) {
            return other != null
                    && virtualUserId == other.virtualUserId
                    && virtualPackageName.equals(other.virtualPackageName)
                    && processName.equals(other.processName);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Owner)) return false;
            Owner owner = (Owner) other;
            return virtualUserId == owner.virtualUserId
                    && originalJobId == owner.originalJobId
                    && virtualPackageName.equals(owner.virtualPackageName)
                    && processName.equals(owner.processName);
        }

        @Override
        public int hashCode() {
            int result = virtualUserId;
            result = 31 * result + virtualPackageName.hashCode();
            result = 31 * result + processName.hashCode();
            result = 31 * result + originalJobId;
            return result;
        }
    }

    static final class JobEntry {
        final Owner owner;
        final int hostJobId;
        final int proxyBpid;
        final long slotLeaseGeneration;
        final int state;

        JobEntry(Owner owner, int hostJobId, int proxyBpid,
                 long slotLeaseGeneration, int state) {
            this.owner = owner;
            this.hostJobId = hostJobId;
            this.proxyBpid = proxyBpid;
            this.slotLeaseGeneration = slotLeaseGeneration;
            this.state = state;
        }

        JobEntry withState(int newState) {
            return new JobEntry(owner, hostJobId, proxyBpid,
                    slotLeaseGeneration, newState);
        }
    }

    private static final class SlotLease {
        final Owner owner;
        final int proxyBpid;
        final long generation;

        SlotLease(Owner owner, int proxyBpid, long generation) {
            this.owner = owner;
            this.proxyBpid = proxyBpid;
            this.generation = generation;
        }
    }

    private static final class ProcessOwnerKey {
        final int userId;
        final String packageName;
        final String processName;

        ProcessOwnerKey(Owner owner) {
            userId = owner.virtualUserId;
            packageName = owner.virtualPackageName;
            processName = owner.processName;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ProcessOwnerKey)) return false;
            ProcessOwnerKey key = (ProcessOwnerKey) other;
            return userId == key.userId
                    && packageName.equals(key.packageName)
                    && processName.equals(key.processName);
        }

        @Override
        public int hashCode() {
            int result = userId;
            result = 31 * result + packageName.hashCode();
            result = 31 * result + processName.hashCode();
            return result;
        }
    }

    private static final class Allocation {
        final int hostJobId;
        final int nextHostJobId;

        Allocation(int hostJobId, int nextHostJobId) {
            this.hostJobId = hostJobId;
            this.nextHostJobId = nextHostJobId;
        }
    }

    private static final class State {
        int nextHostJobId = MIN_HOST_JOB_ID;
        long nextSlotLeaseGeneration = 1L;
        final TreeMap<Integer, JobEntry> entries = new TreeMap<>();

        State copy() {
            State copy = new State();
            copy.nextHostJobId = nextHostJobId;
            copy.nextSlotLeaseGeneration = nextSlotLeaseGeneration;
            copy.entries.putAll(entries);
            return copy;
        }
    }
}
