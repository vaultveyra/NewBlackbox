package top.niunaijun.blackbox.core.system.accounts;

import android.accounts.Account;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class AccountTokenOperationsTest {
    @Test
    public void persistentInvalidationRemovesOnlyAuthTokensAndPreservesUserData()
            throws Exception {
        BUserAccounts bucket = new BUserAccounts();
        bucket.userId = 5;

        Account primary = new Account("primary", "synthetic.type");
        BAccount primaryEntry = bucket.addAccount(primary);
        primaryEntry.authTokens.put("access", "same-secret-value");
        primaryEntry.authTokens.put("legacy-access", "same-secret-value");
        primaryEntry.authTokens.put("refresh", "refresh-secret");
        primaryEntry.accountUserData.put("note", "same-secret-value");

        Account differentType = new Account("other", "different.type");
        BAccount otherEntry = bucket.addAccount(differentType);
        otherEntry.authTokens.put("access", "same-secret-value");
        otherEntry.accountUserData.put("note", "untouched");

        List<Account> matched = new ArrayList<>();
        assertTrue(AccountTokenOperations.invalidatePersistentAuthTokens(
                bucket, "synthetic.type", "same-secret-value", matched));

        assertEquals(Arrays.asList(primary), matched);
        assertFalse(primaryEntry.authTokens.containsValue("same-secret-value"));
        assertNull(primaryEntry.authTokens.get("access"));
        assertNull(primaryEntry.authTokens.get("legacy-access"));
        assertEquals("refresh-secret", primaryEntry.authTokens.get("refresh"));
        assertEquals("same-secret-value", primaryEntry.accountUserData.get("note"));
        assertEquals("same-secret-value", otherEntry.authTokens.get("access"));
        assertEquals("untouched", otherEntry.accountUserData.get("note"));
    }

    @Test
    public void cacheInvalidationMatchesExactPackageUserAccountAndToken() {
        Account account = new Account("synthetic", "synthetic.type");
        TokenCache owner = new TokenCache(
                5, account, "com.example.alpha", "access", "token-a", 9000L);
        TokenCache siblingPackage = new TokenCache(
                5, account, "com.example.beta", "access", "token-a", 9000L);
        TokenCache siblingUser = new TokenCache(
                6, account, "com.example.alpha", "access", "token-a", 9000L);
        TokenCache wrongToken = new TokenCache(
                5, account, "com.example.alpha", "access", "token-b", 9000L);

        assertTrue(AccountTokenOperations.matchesCacheInvalidation(
                owner, "com.example.alpha", 5, account,
                "synthetic.type", "token-a"));
        assertFalse(AccountTokenOperations.matchesCacheInvalidation(
                siblingPackage, "com.example.alpha", 5, account,
                "synthetic.type", "token-a"));
        assertFalse(AccountTokenOperations.matchesCacheInvalidation(
                siblingUser, "com.example.alpha", 5, account,
                "synthetic.type", "token-a"));
        assertFalse(AccountTokenOperations.matchesCacheInvalidation(
                wrongToken, "com.example.alpha", 5, account,
                "synthetic.type", "token-a"));
    }

    @Test
    public void nullOrMismatchedPersistentInvalidationIsANoOp() {
        BUserAccounts bucket = new BUserAccounts();
        bucket.userId = 8;
        Account account = new Account("synthetic", "synthetic.type");
        BAccount entry = bucket.addAccount(account);
        entry.authTokens.put("access", "token");
        entry.accountUserData.put("note", "unchanged");

        assertFalse(AccountTokenOperations.invalidatePersistentAuthTokens(
                bucket, "other.type", "token", new ArrayList<>()));
        assertFalse(AccountTokenOperations.invalidatePersistentAuthTokens(
                bucket, null, "token", new ArrayList<>()));
        assertEquals("token", entry.authTokens.get("access"));
        assertEquals("unchanged", entry.accountUserData.get("note"));
    }
}
