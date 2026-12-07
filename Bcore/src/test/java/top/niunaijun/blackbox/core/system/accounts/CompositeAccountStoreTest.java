package top.niunaijun.blackbox.core.system.accounts;

import android.accounts.Account;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CompositeAccountStoreTest {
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
        try (java.io.FileOutputStream output = new java.io.FileOutputStream(legacy)) {
            output.write(legacyBytes);
        }

        CompositeAccountStore store = new CompositeAccountStore(
                new File(root, "account-scopes.bin"));
        store.saveAll(map(
                new AccountScopeKey("com.example.alpha", 4),
                accountBucket(4, "synthetic", "pw", "token")));

        assertArrayEquals(legacyBytes, readAll(legacy));
        assertFalse(new File(root, "accounts.conf.bak").exists());
    }

    @Test
    public void missingCompositeFileLoadsAsAnEmptyNamespace() throws Exception {
        CompositeAccountStore store = new CompositeAccountStore(
                new File(temporaryFolder.getRoot(), "missing-scopes.bin"));
        assertTrue(store.loadAll().isEmpty());
    }

    @Test
    public void corruptMagicVersionChecksumAndTruncationFailClosed() throws Exception {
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

        byte[] badCrc = valid.clone();
        badCrc[badCrc.length - 1] ^= 1;
        storage.bytes = badCrc;
        assertLoadFails(file, storage);

        storage.bytes = Arrays.copyOf(valid, valid.length - 1);
        assertLoadFails(file, storage);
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
        try {
            new AccountScopeKey("", 1);
            fail("empty package must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
        try {
            new AccountScopeKey("x".repeat(256), 1);
            fail("oversized package must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
        try {
            new AccountScopeKey("com.example.alpha", -1);
            fail("negative userId must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }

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

    private static void assertLoadFails(File file, MemoryStorage storage) throws Exception {
        try {
            new CompositeAccountStore(file, storage).loadAll();
            fail("corrupt composite store must fail closed");
        } catch (IOException expected) {
            // Expected.
        }
    }

    private static byte[] readAll(File file) throws IOException {
        try (java.io.FileInputStream input = new java.io.FileInputStream(file);
             java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[512];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static final class MemoryStorage implements CompositeAccountStore.Storage {
        byte[] bytes;
        boolean failNextWrite;

        @Override
        public byte[] read(File file) {
            return bytes == null ? null : bytes.clone();
        }

        @Override
        public void writeAtomically(File file, byte[] value) throws IOException {
            if (failNextWrite) {
                failNextWrite = false;
                throw new IOException("synthetic atomic write failure");
            }
            bytes = value.clone();
        }
    }
}
