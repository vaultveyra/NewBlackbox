package top.niunaijun.blackbox.core.system.accounts;

import android.accounts.Account;
import android.os.Parcel;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CompositeAccountStoreTest {
    private static final int MAGIC = 0x56564153;
    private static final int VERSION = 1;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private static BUserAccounts accountBucket(int userId, String name,
                                               String password, String token) {
        BUserAccounts accounts = new BUserAccounts();
        accounts.userId = userId;
        BAccount account = new BAccount();
        account.account = new Account(name, "synthetic.type");
        account.password = password;
        account.accountUserData.put("synthetic-key", "data-" + name);
        account.visibility.put("com.example.viewer", 1);
        account.authTokens.put("synthetic-token-type", token);
        account.updateLastAuthenticatedTime = 123456789L + userId;
        accounts.accounts.add(account);
        return accounts;
    }

    private static Map<AccountScopeKey, BUserAccounts> map(Object... pairs) {
        Map<AccountScopeKey, BUserAccounts> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((AccountScopeKey) pairs[i], (BUserAccounts) pairs[i + 1]);
        }
        return result;
    }

    @Test
    public void sameNumericUserIdDifferentPackagesRemainIsolated() throws Exception {
        File file = new File(temporaryFolder.getRoot(), "account-scopes.bin");
        CompositeAccountStore store = new CompositeAccountStore(file);
        AccountScopeKey alphaKey = new AccountScopeKey("com.example.alpha", 5);
        AccountScopeKey betaKey = new AccountScopeKey("com.example.beta", 5);

        store.saveAll(map(
                alphaKey, accountBucket(5, "alpha-account", "alpha-password", "alpha-token"),
                betaKey, accountBucket(5, "beta-account", "beta-password", "beta-token")));

        BUserAccounts alpha = store.get(alphaKey);
        BUserAccounts beta = store.get(betaKey);
        assertNotNull(alpha);
        assertNotNull(beta);
        assertEquals("alpha-password", alpha.accounts.get(0).password);
        assertEquals("alpha-token",
                alpha.accounts.get(0).authTokens.get("synthetic-token-type"));
        assertEquals("beta-password", beta.accounts.get(0).password);
        assertEquals("beta-token",
                beta.accounts.get(0).authTokens.get("synthetic-token-type"));
        assertEquals(2, store.loadAll().size());
    }

    @Test
    public void samePackageDifferentUserIdsRemainIsolated() throws Exception {
        CompositeAccountStore store = new CompositeAccountStore(
                new File(temporaryFolder.getRoot(), "account-scopes-users.bin"));
        AccountScopeKey firstKey = new AccountScopeKey("com.example.alpha", 1);
        AccountScopeKey secondKey = new AccountScopeKey("com.example.alpha", 2);

        store.saveAll(map(
                firstKey, accountBucket(1, "first", "pw-1", "token-1"),
                secondKey, accountBucket(2, "second", "pw-2", "token-2")));

        assertEquals("pw-1", store.get(firstKey).accounts.get(0).password);
        assertEquals("pw-2", store.get(secondKey).accounts.get(0).password);
    }

    @Test
    public void persistenceRoundTripRetainsLegacyBUserAccountsPayload() throws Exception {
        CompositeAccountStore store = new CompositeAccountStore(
                new File(temporaryFolder.getRoot(), "account-scopes-parcel.bin"));
        AccountScopeKey key = new AccountScopeKey("com.example.parcel", 13);
        BUserAccounts source = accountBucket(
                13, "parcel-account", "parcel-password", "parcel-auth-token");
        store.saveAll(map(key, source));

        BUserAccounts restored = store.get(key);
        assertEquals(13, restored.userId);
        assertEquals(1, restored.accounts.size());
        BAccount restoredAccount = restored.accounts.get(0);
        assertEquals(new Account("parcel-account", "synthetic.type"),
                restoredAccount.account);
        assertEquals("parcel-password", restoredAccount.password);
        assertEquals("data-parcel-account",
                restoredAccount.accountUserData.get("synthetic-key"));
        assertEquals(Integer.valueOf(1),
                restoredAccount.visibility.get("com.example.viewer"));
        assertEquals("parcel-auth-token",
                restoredAccount.authTokens.get("synthetic-token-type"));
        assertEquals(123456802L, restoredAccount.updateLastAuthenticatedTime);
    }

    @Test
    public void compositeStoreNeverTouchesLegacyAccountsConf() throws Exception {
        File root = temporaryFolder.getRoot();
        File legacy = new File(root, "accounts.conf");
        byte[] legacyBytes = new byte[]{0, 1, 2, 3, 10, 13, -1, 99};
        try (FileOutputStream output = new FileOutputStream(legacy)) {
            output.write(legacyBytes);
        }

        CompositeAccountStore store = new CompositeAccountStore(
                new File(root, "account-scopes.bin"));
        store.saveAll(map(
                new AccountScopeKey("com.example.alpha", 4),
                accountBucket(4, "synthetic", "pw", "token")));

        assertArrayEquals(legacyBytes, Files.readAllBytes(legacy.toPath()));
        assertFalse(new File(root, "accounts.conf.bak").exists());
    }

    @Test
    public void missingCompositeFileLoadsAsAnEmptyNamespace() throws Exception {
        CompositeAccountStore store = new CompositeAccountStore(
                new File(temporaryFolder.getRoot(), "missing-scopes.bin"));
        assertTrue(store.loadAll().isEmpty());
    }

    @Test
    public void corruptMagicVersionLengthChecksumAndTruncationFailClosed() throws Exception {
        MemoryStorage storage = new MemoryStorage();
        File file = new File(temporaryFolder.getRoot(), "memory-scopes.bin");
        CompositeAccountStore store = new CompositeAccountStore(file, storage);
        store.saveAll(map(
                new AccountScopeKey("com.example.alpha", 2),
                accountBucket(2, "synthetic", "pw", "token")));
        byte[] valid = storage.bytes.clone();

        byte[] badMagic = valid.clone();
        badMagic[0] ^= 0x7f;
        storage.bytes = badMagic;
        assertLoadFails(file, storage);

        byte[] badVersion = valid.clone();
        badVersion[7] = 2;
        storage.bytes = badVersion;
        assertLoadFails(file, storage);

        byte[] badLength = valid.clone();
        badLength[11] ^= 0x01;
        storage.bytes = badLength;
        assertLoadFails(file, storage);

        byte[] badCrc = valid.clone();
        badCrc[19] ^= 1;
        storage.bytes = badCrc;
        assertLoadFails(file, storage);

        storage.bytes = Arrays.copyOf(valid, valid.length - 1);
        assertLoadFails(file, storage);

        byte[] trailing = Arrays.copyOf(valid, valid.length + 1);
        trailing[trailing.length - 1] = 0x55;
        storage.bytes = trailing;
        assertLoadFails(file, storage);
    }

    @Test
    public void duplicateCompositeKeysFailClosedOnDecode() throws Exception {
        MemoryStorage storage = new MemoryStorage(duplicateRecordFile());
        CompositeAccountStore store = new CompositeAccountStore(
                new File(temporaryFolder.getRoot(), "duplicate.bin"), storage);
        assertLoadFails(store);
    }

    @Test
    public void failedAtomicCommitKeepsPreviousCommittedCompositeState() throws Exception {
        MemoryStorage storage = new MemoryStorage();
        File file = new File(temporaryFolder.getRoot(), "memory-atomic-scopes.bin");
        CompositeAccountStore store = new CompositeAccountStore(file, storage);
        AccountScopeKey key = new AccountScopeKey("com.example.alpha", 3);
        store.saveAll(map(key, accountBucket(3, "synthetic", "old-password", "old-token")));
        byte[] previousCommittedBytes = storage.bytes.clone();

        storage.failNextWrite = true;
        try {
            store.saveAll(map(
                    key, accountBucket(3, "synthetic", "new-password", "new-token")));
            fail("expected synthetic AtomicFile commit error");
        } catch (IOException expected) {
            // Expected: mutation is not reported as committed.
        }

        assertArrayEquals(previousCommittedBytes, storage.bytes);
        CompositeAccountStore reopened = new CompositeAccountStore(file, storage);
        assertEquals("old-password", reopened.get(key).accounts.get(0).password);
        assertEquals("old-token", reopened.get(key).accounts.get(0)
                .authTokens.get("synthetic-token-type"));
    }

    @Test
    public void removeIsExactIdempotentAndPreservesSiblingPackages() throws Exception {
        CompositeAccountStore store = new CompositeAccountStore(
                new File(temporaryFolder.getRoot(), "remove-scopes.bin"));
        AccountScopeKey alpha = new AccountScopeKey("com.example.alpha", 6);
        AccountScopeKey beta = new AccountScopeKey("com.example.beta", 6);
        store.saveAll(map(alpha, accountBucket(6, "alpha", "a", "ta"),
                beta, accountBucket(6, "beta", "b", "tb")));

        assertTrue(store.remove(alpha));
        assertFalse(store.remove(alpha));
        assertNull(store.get(alpha));
        assertEquals("b", store.get(beta).accounts.get(0).password);
    }

    @Test
    public void invalidPackageAndMismatchingNestedUserIdAreRejected() throws Exception {
        assertInvalidKey("", 1);
        assertInvalidKey("x".repeat(256), 1);
        assertInvalidKey("com.example.alpha", -1);

        CompositeAccountStore store = new CompositeAccountStore(
                new File(temporaryFolder.getRoot(), "scope-mismatch.bin"));
        AccountScopeKey key = new AccountScopeKey("com.example.alpha", 10);
        try {
            store.saveAll(map(key, accountBucket(11, "bad", "pw", "token")));
            fail("nested BUserAccounts userId mismatch must be rejected");
        } catch (IOException expected) {
            // Expected.
        }
    }

    @Test
    public void recordsAreSerializedInDeterministicCompositeKeyOrder() throws Exception {
        MemoryStorage firstStorage = new MemoryStorage();
        CompositeAccountStore first = new CompositeAccountStore(
                new File(temporaryFolder.getRoot(), "ordered-first.bin"), firstStorage);
        first.saveAll(map(
                new AccountScopeKey("com.example.zeta", 9), accountBucket(9, "z", "z", "z"),
                new AccountScopeKey("com.example.alpha", 2), accountBucket(2, "a", "a", "a")));

        MemoryStorage secondStorage = new MemoryStorage();
        CompositeAccountStore second = new CompositeAccountStore(
                new File(temporaryFolder.getRoot(), "ordered-second.bin"), secondStorage);
        second.saveAll(map(
                new AccountScopeKey("com.example.alpha", 2), accountBucket(2, "a", "a", "a"),
                new AccountScopeKey("com.example.zeta", 9), accountBucket(9, "z", "z", "z")));

        assertArrayEquals(firstStorage.bytes, secondStorage.bytes);
    }

    @Test
    public void separateStoreInstancesSerializeAtomicWritesForOnePath() throws Exception {
        File file = new File(temporaryFolder.getRoot(), "shared-store.bin");
        CompositeAccountStore first = new CompositeAccountStore(file);
        CompositeAccountStore second = new CompositeAccountStore(file);
        int workers = 2;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> a = executor.submit(() -> {
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("start timeout");
                }
                first.saveAll(map(
                        new AccountScopeKey("com.example.alpha", 1),
                        accountBucket(1, "a", "a", "a")));
                return null;
            });
            Future<?> b = executor.submit(() -> {
                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("start timeout");
                }
                second.saveAll(map(
                        new AccountScopeKey("com.example.beta", 2),
                        accountBucket(2, "b", "b", "b")));
                return null;
            });
            start.countDown();
            a.get(20, TimeUnit.SECONDS);
            b.get(20, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        CompositeAccountStore reopened = new CompositeAccountStore(file);
        Map<AccountScopeKey, BUserAccounts> decoded = reopened.loadAll();
        assertEquals(1, decoded.size());
        assertTrue(decoded.containsKey(new AccountScopeKey("com.example.alpha", 1))
                || decoded.containsKey(new AccountScopeKey("com.example.beta", 2)));
    }

    private static void assertInvalidKey(String packageName, int userId) {
        try {
            new AccountScopeKey(packageName, userId);
            fail("invalid composite key must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    private static void assertLoadFails(File file, MemoryStorage storage) throws Exception {
        assertLoadFails(new CompositeAccountStore(file, storage));
    }

    private static void assertLoadFails(CompositeAccountStore store) throws Exception {
        try {
            store.loadAll();
            fail("corrupt composite store must fail closed");
        } catch (IOException expected) {
            // Expected.
        }
    }

    private static byte[] bucketBytes(int userId) {
        Parcel parcel = Parcel.obtain();
        try {
            accountBucket(userId, "duplicate", "password", "token")
                    .writeToParcel(parcel, 0);
            return parcel.marshall();
        } finally {
            parcel.recycle();
        }
    }

    private static byte[] duplicateRecordFile() throws Exception {
        ByteArrayOutputStream payloadBytes = new ByteArrayOutputStream();
        DataOutputStream payload = new DataOutputStream(payloadBytes);
        payload.writeInt(2);
        byte[] packageBytes = "com.example.duplicate".getBytes(StandardCharsets.UTF_8);
        byte[] bucket = bucketBytes(5);
        for (int i = 0; i < 2; i++) {
            payload.writeInt(packageBytes.length);
            payload.write(packageBytes);
            payload.writeInt(5);
            payload.writeInt(bucket.length);
            payload.write(bucket);
        }
        payload.flush();
        byte[] body = payloadBytes.toByteArray();
        CRC32 crc = new CRC32();
        crc.update(body);

        ByteArrayOutputStream fileBytes = new ByteArrayOutputStream();
        DataOutputStream file = new DataOutputStream(fileBytes);
        file.writeInt(MAGIC);
        file.writeInt(VERSION);
        file.writeInt(body.length);
        file.writeLong(crc.getValue());
        file.write(body);
        file.flush();
        return fileBytes.toByteArray();
    }

    @Test
    public void removeUserPurgesAllPackagesForOnlyTheTargetUser() throws Exception {
        MemoryStorage storage = new MemoryStorage();
        File file = new File(temporaryFolder.getRoot(), "remove-user-scopes.bin");
        CompositeAccountStore store = new CompositeAccountStore(file, storage);
        AccountScopeKey alphaFive = new AccountScopeKey("com.example.alpha", 5);
        AccountScopeKey betaFive = new AccountScopeKey("com.example.beta", 5);
        AccountScopeKey alphaSix = new AccountScopeKey("com.example.alpha", 6);
        AccountScopeKey gammaSeven = new AccountScopeKey("com.example.gamma", 7);
        store.saveAll(map(
                alphaFive, accountBucket(5, "alpha-five", "pw-a5", "ta5"),
                betaFive, accountBucket(5, "beta-five", "pw-b5", "tb5"),
                alphaSix, accountBucket(6, "alpha-six", "pw-a6", "ta6"),
                gammaSeven, accountBucket(7, "gamma-seven", "pw-g7", "tg7")));

        assertEquals(2, store.removeUser(5));
        Map<AccountScopeKey, BUserAccounts> after = store.loadAll();
        assertFalse(after.containsKey(alphaFive));
        assertFalse(after.containsKey(betaFive));
        assertEquals("pw-a6", after.get(alphaSix).accounts.get(0).password);
        assertEquals("pw-g7", after.get(gammaSeven).accounts.get(0).password);
    }

    @Test
    public void failedRemoveUserAtomicCommitPreservesPreviousCommittedBytes()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        File file = new File(temporaryFolder.getRoot(), "remove-user-write-failure.bin");
        CompositeAccountStore store = new CompositeAccountStore(file, storage);
        AccountScopeKey alphaFive = new AccountScopeKey("com.example.alpha", 5);
        AccountScopeKey betaFive = new AccountScopeKey("com.example.beta", 5);
        AccountScopeKey alphaSix = new AccountScopeKey("com.example.alpha", 6);
        store.saveAll(map(
                alphaFive, accountBucket(5, "alpha-five", "pw-a5", "ta5"),
                betaFive, accountBucket(5, "beta-five", "pw-b5", "tb5"),
                alphaSix, accountBucket(6, "alpha-six", "pw-a6", "ta6")));
        byte[] before = storage.bytes.clone();

        storage.failNextWrite = true;
        try {
            store.removeUser(5);
            fail("expected synthetic AtomicFile removal failure");
        } catch (IOException expected) {
            // Expected: no successful purge result is returned.
        }

        assertArrayEquals(before, storage.bytes);
        CompositeAccountStore reopened = new CompositeAccountStore(file, storage);
        assertNotNull(reopened.get(alphaFive));
        assertNotNull(reopened.get(betaFive));
        assertNotNull(reopened.get(alphaSix));
    }

    @Test
    public void removeUserIsIdempotentAndReadbackFailureNeverReportsSuccess()
            throws Exception {
        MemoryStorage storage = new MemoryStorage();
        File file = new File(temporaryFolder.getRoot(), "remove-user-readback-failure.bin");
        CompositeAccountStore store = new CompositeAccountStore(file, storage);
        AccountScopeKey alphaFive = new AccountScopeKey("com.example.alpha", 5);
        AccountScopeKey betaFive = new AccountScopeKey("com.example.beta", 5);
        AccountScopeKey betaSix = new AccountScopeKey("com.example.beta", 6);
        store.saveAll(map(
                alphaFive, accountBucket(5, "alpha-five", "pw-a5", "ta5"),
                betaFive, accountBucket(5, "beta-five", "pw-b5", "tb5"),
                betaSix, accountBucket(6, "beta-six", "pw-b6", "tb6")));

        storage.failReadAfterWrite = true;
        try {
            store.removeUser(5);
            fail("readback failure must not report a verified purge");
        } catch (IOException expected) {
            // The atomic commit may have happened, but success is not claimed
            // until an independent readback succeeds.
        }

        CompositeAccountStore retry = new CompositeAccountStore(file, storage);
        assertEquals(0, retry.removeUser(5));
        assertNull(retry.get(alphaFive));
        assertNull(retry.get(betaFive));
        assertEquals("pw-b6", retry.get(betaSix).accounts.get(0).password);
    }

    private static final class MemoryStorage implements CompositeAccountStore.Storage {
        byte[] bytes;
        boolean failNextWrite;
        boolean failNextRead;
        boolean failReadAfterWrite;

        MemoryStorage() {
        }

        MemoryStorage(byte[] initial) {
            bytes = initial.clone();
        }

        @Override
        public byte[] read(File file) throws IOException {
            if (failNextRead) {
                failNextRead = false;
                throw new IOException("synthetic readback failure");
            }
            return bytes == null ? null : bytes.clone();
        }

        @Override
        public void writeAtomically(File file, byte[] value) throws IOException {
            if (failNextWrite) {
                failNextWrite = false;
                throw new IOException("synthetic atomic write failure");
            }
            bytes = value.clone();
            if (failReadAfterWrite) {
                failReadAfterWrite = false;
                failNextRead = true;
            }
        }
    }
}
