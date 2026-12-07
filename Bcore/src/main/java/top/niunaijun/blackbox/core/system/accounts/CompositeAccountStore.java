package top.niunaijun.blackbox.core.system.accounts;

import android.os.Parcel;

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
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;

/**
 * Independent package/user-scoped AccountManager store.
 *
 * It never opens accounts.conf and provides no legacy import/fallback path.
 * BUserAccounts parcel order remains owned by BUserAccounts itself; this
 * container persists the composite key outside that legacy Parcelable.
 */
public final class CompositeAccountStore {
    private static final int MAGIC = 0x56564153; // "VVAS"
    private static final int SCHEMA_VERSION = 1;
    private static final int HEADER_BYTES = 20;
    private static final int MAX_FILE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_RECORDS = 10000;
    private static final int MAX_PACKAGE_BYTES = 255;

    private final File mFile;
    private static final ConcurrentHashMap<String, Object> FILE_LOCKS =
            new ConcurrentHashMap<>();

    private final Storage mStorage;
    private final Object mLock;

    public CompositeAccountStore(File file) {
        this(file, new AtomicFileStorage());
    }

    CompositeAccountStore(File file, Storage storage) {
        if (file == null || storage == null) {
            throw new IllegalArgumentException("Composite store file/storage is null");
        }
        mFile = file;
        mStorage = storage;
        String path = file.getAbsolutePath();
        Object candidate = new Object();
        Object existing = FILE_LOCKS.putIfAbsent(path, candidate);
        mLock = existing == null ? candidate : existing;
    }

    /**
     * Loads only account-scopes.bin. Missing file means an empty new namespace.
     * Corrupt or unknown schema throws; legacy accounts.conf is never consulted.
     */
    public Map<AccountScopeKey, BUserAccounts> loadAll() throws IOException {
        synchronized (mLock) {
            byte[] bytes = mStorage.read(mFile);
            if (bytes == null) {
                return new LinkedHashMap<>();
            }
            return decode(bytes);
        }
    }

    /**
     * Atomically replaces the composite namespace. The input must be a
     * defensive caller snapshot; the method validates and serializes it before
     * committing the file.
     */
    public void saveAll(Map<AccountScopeKey, BUserAccounts> accounts)
            throws IOException {
        if (accounts == null) {
            throw new IllegalArgumentException("Composite account map is null");
        }
        synchronized (mLock) {
            byte[] encoded = encode(accounts);
            mStorage.writeAtomically(mFile, encoded);
        }
    }

    public BUserAccounts get(AccountScopeKey key) throws IOException {
        if (key == null) {
            throw new IllegalArgumentException("Account scope key is null");
        }
        synchronized (mLock) {
            byte[] bytes = mStorage.read(mFile);
            if (bytes == null) {
                return null;
            }
            BUserAccounts found = decode(bytes).get(key);
            return found == null ? null : cloneAccounts(found);
        }
    }

    /**
     * Removes exactly one composite key. An absent key is an idempotent no-op.
     * No numeric-only legacy record is consulted or removed.
     */
    public boolean remove(AccountScopeKey key) throws IOException {
        if (key == null) {
            throw new IllegalArgumentException("Account scope key is null");
        }
        synchronized (mLock) {
            byte[] current = mStorage.read(mFile);
            if (current == null) {
                return false;
            }
            Map<AccountScopeKey, BUserAccounts> accounts = decode(current);
            if (accounts.remove(key) == null) {
                return false;
            }
            mStorage.writeAtomically(mFile, encode(accounts));
            return true;
        }
    }

    /**
     * Atomically removes every package scope belonging to one exact virtual
     * user. Sibling users are retained. The committed bytes are independently
     * read back and decoded before success is reported.
     *
     * @return number of composite package scopes removed
     */
    public int removeUser(int virtualUserId) throws IOException {
        if (virtualUserId < 0) {
            throw new IllegalArgumentException("virtualUserId must be non-negative");
        }
        synchronized (mLock) {
            byte[] current = mStorage.read(mFile);
            if (current == null) {
                return 0;
            }
            Map<AccountScopeKey, BUserAccounts> accounts = decode(current);
            Map<AccountScopeKey, BUserAccounts> retained = new LinkedHashMap<>();
            int removed = 0;
            for (Map.Entry<AccountScopeKey, BUserAccounts> entry : accounts.entrySet()) {
                if (entry.getKey().virtualUserId == virtualUserId) {
                    removed++;
                } else {
                    retained.put(entry.getKey(), entry.getValue());
                }
            }
            if (removed == 0) {
                return 0;
            }

            byte[] committed = encode(retained);
            mStorage.writeAtomically(mFile, committed);

            byte[] readback = mStorage.read(mFile);
            if (readback == null || !java.util.Arrays.equals(committed, readback)) {
                throw new IOException("composite user-scope purge readback mismatch");
            }
            Map<AccountScopeKey, BUserAccounts> verified = decode(readback);
            for (AccountScopeKey key : verified.keySet()) {
                if (key.virtualUserId == virtualUserId) {
                    throw new IOException("target virtual user remains in composite store");
                }
            }
            return removed;
        }
    }

    public boolean exists(AccountScopeKey key) throws IOException {
        if (key == null) {
            return false;
        }
        synchronized (mLock) {
            byte[] current = mStorage.read(mFile);
            return current != null && decode(current).containsKey(key);
        }
    }

    private static byte[] encode(Map<AccountScopeKey, BUserAccounts> accounts)
            throws IOException {
        if (accounts.size() > MAX_RECORDS) {
            throw new IOException("Too many composite account records");
        }

        List<Map.Entry<AccountScopeKey, BUserAccounts>> entries =
                new ArrayList<>(accounts.entrySet());
        Collections.sort(entries,
                new Comparator<Map.Entry<AccountScopeKey, BUserAccounts>>() {
                    @Override
                    public int compare(Map.Entry<AccountScopeKey, BUserAccounts> left,
                                       Map.Entry<AccountScopeKey, BUserAccounts> right) {
                        return left.getKey().compareTo(right.getKey());
                    }
                });

        ByteArrayOutputStream payloadBytes = new ByteArrayOutputStream();
        DataOutputStream payload = new DataOutputStream(payloadBytes);
        payload.writeInt(entries.size());

        AccountScopeKey previous = null;
        for (Map.Entry<AccountScopeKey, BUserAccounts> entry : entries) {
            AccountScopeKey key = entry.getKey();
            BUserAccounts value = entry.getValue();
            validateRecord(key, value);
            if (previous != null && previous.compareTo(key) == 0) {
                throw new IOException("Duplicate composite account key: " + key);
            }
            previous = key;

            byte[] packageBytes =
                    key.virtualPackageName.getBytes(StandardCharsets.UTF_8);
            byte[] accountPayload = marshallAccounts(value);
            payload.writeInt(packageBytes.length);
            payload.write(packageBytes);
            payload.writeInt(key.virtualUserId);
            payload.writeInt(accountPayload.length);
            payload.write(accountPayload);
            if (payloadBytes.size() > MAX_FILE_BYTES - HEADER_BYTES) {
                throw new IOException("Composite account payload exceeds file limit");
            }
        }
        payload.flush();
        byte[] rawPayload = payloadBytes.toByteArray();
        if (rawPayload.length > MAX_FILE_BYTES - HEADER_BYTES) {
            throw new IOException("Composite account payload exceeds file limit");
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

    private static Map<AccountScopeKey, BUserAccounts> decode(byte[] bytes)
            throws IOException {
        if (bytes == null || bytes.length < HEADER_BYTES || bytes.length > MAX_FILE_BYTES) {
            throw new IOException("Invalid composite account store file size");
        }

        DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes));
        int magic = input.readInt();
        int version = input.readInt();
        int payloadLength = input.readInt();
        long expectedCrc = input.readLong();

        if (magic != MAGIC) {
            throw new IOException("Composite account store magic mismatch");
        }
        if (version != SCHEMA_VERSION) {
            throw new IOException("Unsupported composite account store version: " + version);
        }
        if (payloadLength < 4 || payloadLength != bytes.length - HEADER_BYTES) {
            throw new IOException("Composite account payload length mismatch");
        }

        byte[] payloadBytes = new byte[payloadLength];
        input.readFully(payloadBytes);
        if (input.available() != 0) {
            throw new IOException("Trailing bytes after composite account payload");
        }
        CRC32 crc = new CRC32();
        crc.update(payloadBytes);
        if (crc.getValue() != expectedCrc) {
            throw new IOException("Composite account store checksum mismatch");
        }

        DataInputStream payload = new DataInputStream(new ByteArrayInputStream(payloadBytes));
        int count = payload.readInt();
        if (count < 0 || count > MAX_RECORDS) {
            throw new IOException("Invalid composite account record count");
        }

        Map<AccountScopeKey, BUserAccounts> result = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            int packageLength = payload.readInt();
            if (packageLength < 1 || packageLength > MAX_PACKAGE_BYTES) {
                throw new IOException("Invalid composite package-name length");
            }
            byte[] packageBytes = new byte[packageLength];
            payload.readFully(packageBytes);
            String packageName = new String(packageBytes, StandardCharsets.UTF_8);
            if (!java.util.Arrays.equals(
                    packageBytes, packageName.getBytes(StandardCharsets.UTF_8))) {
                throw new IOException("Malformed UTF-8 composite package name");
            }

            int userId = payload.readInt();
            if (userId < 0) {
                throw new IOException("Negative virtual user ID in composite store");
            }

            int accountPayloadLength = payload.readInt();
            if (accountPayloadLength < 0
                    || accountPayloadLength > MAX_FILE_BYTES
                    || accountPayloadLength > payload.available()) {
                throw new IOException("Invalid nested account parcel length");
            }
            byte[] accountPayload = new byte[accountPayloadLength];
            payload.readFully(accountPayload);

            AccountScopeKey key;
            try {
                key = new AccountScopeKey(packageName, userId);
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid composite account key", e);
            }
            BUserAccounts value = unmarshallAccounts(accountPayload);
            if (value.userId != userId) {
                throw new IOException("Nested BUserAccounts userId does not match composite key");
            }
            validateRecord(key, value);
            if (result.put(key, value) != null) {
                throw new IOException("Duplicate composite account key: " + key);
            }
        }
        if (payload.available() != 0) {
            throw new IOException("Trailing bytes inside composite account payload");
        }
        return result;
    }

    private static void validateRecord(AccountScopeKey key, BUserAccounts value)
            throws IOException {
        if (key == null || value == null) {
            throw new IOException("Null composite account record");
        }
        try {
            new AccountScopeKey(key.virtualPackageName, key.virtualUserId);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid composite account key", e);
        }
        if (value.userId != key.virtualUserId) {
            throw new IOException("BUserAccounts userId does not match composite key");
        }
        synchronized (value.lock) {
            if (value.accounts == null) {
                throw new IOException("BUserAccounts account list is null");
            }
            for (BAccount account : value.accounts) {
                if (account == null || account.account == null
                        || account.account.name == null || account.account.type == null
                        || account.accountUserData == null || account.visibility == null
                        || account.authTokens == null) {
                    throw new IOException("Invalid BAccount payload in composite store");
                }
            }
        }
    }

    private static byte[] marshallAccounts(BUserAccounts accounts) throws IOException {
        synchronized (accounts.lock) {
            Parcel parcel = Parcel.obtain();
            try {
                accounts.writeToParcel(parcel, 0);
                byte[] bytes = parcel.marshall();
                if (bytes.length <= 0 || bytes.length > MAX_FILE_BYTES) {
                    throw new IOException("Nested BUserAccounts parcel length is invalid");
                }
                return bytes;
            } finally {
                parcel.recycle();
            }
        }
    }

    private static BUserAccounts unmarshallAccounts(byte[] bytes) throws IOException {
        Parcel parcel = Parcel.obtain();
        try {
            parcel.unmarshall(bytes, 0, bytes.length);
            parcel.setDataPosition(0);
            BUserAccounts accounts = BUserAccounts.CREATOR.createFromParcel(parcel);
            if (accounts == null || parcel.dataAvail() != 0) {
                throw new IOException("Invalid nested BUserAccounts parcel");
            }
            return accounts;
        } catch (RuntimeException e) {
            throw new IOException("Unable to decode nested BUserAccounts parcel", e);
        } finally {
            parcel.recycle();
        }
    }

    private static BUserAccounts cloneAccounts(BUserAccounts accounts)
            throws IOException {
        return unmarshallAccounts(marshallAccounts(accounts));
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
                        throw new IOException("Composite account store exceeds file limit");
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
                throw new IOException("Could not create composite account directory");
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
}
