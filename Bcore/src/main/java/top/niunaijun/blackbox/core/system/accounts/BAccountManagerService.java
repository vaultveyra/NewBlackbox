package top.niunaijun.blackbox.core.system.accounts;

import android.accounts.AbstractAccountAuthenticator;
import android.accounts.Account;
import android.accounts.AccountManager;
import android.accounts.AuthenticatorDescription;
import android.accounts.IAccountAuthenticator;
import android.accounts.IAccountAuthenticatorResponse;
import android.accounts.IAccountManagerResponse;
import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.content.res.XmlResourceParser;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.Log;
import android.util.Xml;

import androidx.annotation.NonNull;
import androidx.core.util.AtomicFile;
import androidx.core.util.Preconditions;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import black.com.android.internal.BRRstyleable;
import black.com.android.internal.RstyleableStatic;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.core.system.ProcessRecord;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.core.system.pm.PackageMonitor;
import top.niunaijun.blackbox.core.system.user.BUserHandle;
import top.niunaijun.blackbox.core.system.user.BUserManagerService;
import top.niunaijun.blackbox.utils.ArrayUtils;
import top.niunaijun.blackbox.utils.CloseUtils;
import top.niunaijun.blackbox.utils.FileUtils;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.AccountManagerCompat;


@SuppressLint("InlinedApi")
public class BAccountManagerService extends IBAccountManagerService.Stub implements ISystemService , PackageMonitor {
    private static final String TAG = "AccountManagerService";

    private static BAccountManagerService sService = new BAccountManagerService();

    private static final Account[] EMPTY_ACCOUNT_ARRAY = new Account[]{};

    
    private static final int MESSAGE_TIMED_OUT = 3;
    private static final int MESSAGE_COPY_SHARED_ACCOUNT = 4;

    private final BPackageManagerService mPms;
    private final Map<AccountScopeKey, BUserAccounts> mScopedUserAccountsMap = new HashMap<>();
    private final Object mScopedAccountsLock = new Object();
    private final Object mCompositeTransactionLock = new Object();
    private CompositeAccountStore mCompositeAccountStore;
    private volatile boolean mCompositeStoreReady;
    private final AuthenticatorCache mAuthenticatorCache = new AuthenticatorCache();

    private final LinkedList<TokenCache> mTokenCaches = new LinkedList<>();
    private final LinkedHashMap<String, Session> mSessions = new LinkedHashMap<String, Session>();
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private final Context mContext;

    public static BAccountManagerService get() {
        return sService;
    }

    public BAccountManagerService() {
        mContext = BlackBoxCore.getContext();
        mPms = BPackageManagerService.get();
    }

    @Override
    public void systemReady() {
        mCompositeStoreReady = false;
        try {
            mCompositeAccountStore =
                    new CompositeAccountStore(BEnvironment.getAccountScopesConf());
            Map<AccountScopeKey, BUserAccounts> loaded =
                    mCompositeAccountStore.loadAll();
            synchronized (mScopedAccountsLock) {
                mScopedUserAccountsMap.clear();
                mScopedUserAccountsMap.putAll(loaded);
            }
            mCompositeStoreReady = true;
        } catch (IOException e) {
            mCompositeAccountStore = null;
            mCompositeStoreReady = false;
            Slog.e(TAG, "Composite AccountManager store failed to load; refusing legacy fallback", e);
        }
        loadAuthenticatorCache(null);
        mPms.addPackageMonitor(this);
    }

    @Override
    public void onPackageUninstalled(String packageName, boolean isRemove, int userId) {
        loadAuthenticatorCache(null);
    }

    @Override
    public void onPackageInstalled(String packageName, int userId) {
        loadAuthenticatorCache(packageName);
    }

    private AccountScope captureCallerScope(int userId) {
        if (!mCompositeStoreReady || mCompositeAccountStore == null) {
            throw new IllegalStateException("Composite AccountManager store is unavailable");
        }
        return AccountScopeResolver.captureForVirtualCaller(userId);
    }

    private BUserAccounts getUserAccounts(AccountScope scope) {
        if (scope == null || !mCompositeStoreReady || mCompositeAccountStore == null) {
            throw new SecurityException("No valid composite AccountScope");
        }
        try {
            // Gate admission precedes both map lookup and lazy bucket creation.
            // A deletion that closes this user's gate can therefore never be
            // followed by a late AccountManager map resurrection.
            return AccountScopeAdmission.runWithSystemLease(
                    scope, () -> getUserAccountsWhileAdmitted(scope));
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException(
                    "Could not admit composite AccountManager bucket lookup", failure);
        }
    }

    private BUserAccounts getUserAccountsWhileAdmitted(AccountScope scope) {
        if (!AccountScopeResolver.isCurrent(scope)) {
            throw new SecurityException("AccountScope is stale or no longer ACTIVE");
        }
        synchronized (mCompositeTransactionLock) {
            synchronized (mScopedAccountsLock) {
                BUserAccounts accounts = mScopedUserAccountsMap.get(scope.key);
                if (accounts == null) {
                    accounts = new BUserAccounts();
                    accounts.userId = scope.key.virtualUserId;
                    mScopedUserAccountsMap.put(scope.key, accounts);
                } else if (accounts.userId != scope.key.virtualUserId) {
                    throw new IllegalStateException("Composite AccountScope userId mismatch");
                }
                return accounts;
            }
        }
    }

    private interface AccountMutation {
        boolean apply(BUserAccounts accounts);
    }

    /**
     * Mutate one authenticated composite bucket and persist before success.
     * Failed AtomicFile writes restore the same live bucket object from a deep
     * Parcel snapshot so in-flight readers cannot observe uncommitted changes.
     */
    private boolean commitScopeMutation(AccountScope scope, BUserAccounts accounts,
                                        AccountMutation mutation) {
        if (scope == null || accounts == null || mutation == null) {
            throw new IllegalArgumentException("AccountScope, bucket and mutation are required");
        }
        try {
            // The admission lease spans the full in-memory mutation, atomic
            // persistence and rollback/publication window. Deletion closes
            // admission and drains this lease before committing DELETING.
            return AccountScopeAdmission.runWithSystemLease(scope, () -> commitScopeMutationWhileAdmitted(scope, accounts, mutation));
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException(
                    "Could not complete admitted composite AccountManager mutation", failure);
        }
    }

    private boolean commitScopeMutationWhileAdmitted(
            AccountScope scope, BUserAccounts accounts, AccountMutation mutation) {
        synchronized (mCompositeTransactionLock) {
            if (!mCompositeStoreReady || mCompositeAccountStore == null
                    || !AccountScopeResolver.isCurrent(scope)) {
                throw new SecurityException("AccountScope is stale or composite store is unavailable");
            }
            BUserAccounts before = copyAccountBucket(accounts);
            try {
                boolean changed;
                synchronized (accounts.lock) {
                    changed = mutation.apply(accounts);
                }
                if (!changed) {
                    return false;
                }
                Map<AccountScopeKey, BUserAccounts> candidate = new HashMap<>();
                synchronized (mScopedAccountsLock) {
                    if (mScopedUserAccountsMap.get(scope.key) != accounts) {
                        throw new SecurityException("Composite account bucket was replaced");
                    }
                    candidate.putAll(mScopedUserAccountsMap);
                }
                mCompositeAccountStore.saveAll(candidate);
                return true;
            } catch (IOException | RuntimeException failure) {
                restoreAccountBucket(accounts, before);
                throw new IllegalStateException(
                        "Composite AccountManager mutation was not committed", failure);
            }
        }
    }

    private BUserAccounts copyAccountBucket(BUserAccounts source) {
        Parcel parcel = Parcel.obtain();
        try {
            synchronized (source.lock) {
                source.writeToParcel(parcel, 0);
                byte[] encoded = parcel.marshall();
                Parcel copyParcel = Parcel.obtain();
                try {
                    copyParcel.unmarshall(encoded, 0, encoded.length);
                    copyParcel.setDataPosition(0);
                    BUserAccounts copy = BUserAccounts.CREATOR.createFromParcel(copyParcel);
                    if (copy == null || copy.userId != source.userId) {
                        throw new IllegalStateException("Could not snapshot composite account bucket");
                    }
                    return copy;
                } finally {
                    copyParcel.recycle();
                }
            }
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Could not snapshot composite account bucket", failure);
        } finally {
            parcel.recycle();
        }
    }

    private void restoreAccountBucket(BUserAccounts target, BUserAccounts snapshot) {
        synchronized (target.lock) {
            target.userId = snapshot.userId;
            target.accounts = snapshot.accounts;
        }
    }

    @Override
    public String getPassword(Account account, int userId) throws RemoteException {
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, "getPassword: " + account
                    + ", caller's uid " + Binder.getCallingUid()
                    + ", pid " + Binder.getCallingPid());
        }
        if (account == null) throw new IllegalArgumentException("account is null");
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        return readPasswordInternal(accounts, account);
    }

    @Override
    public String getUserData(Account account, String key, int userId) throws RemoteException {
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            String msg = String.format("getUserData( account: %s, key: %s, callerUid: %s, pid: %s",
                    account, key, Binder.getCallingUid(), Binder.getCallingPid());
            Log.v(TAG, msg);
        }
        Objects.requireNonNull(account, "account cannot be null");
        Objects.requireNonNull(key, "key cannot be null");
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        return readUserDataInternal(accounts, account, key);
    }

    @Override
    public AuthenticatorDescription[] getAuthenticatorTypes(int userId) throws RemoteException {
        
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts userAccounts = getUserAccounts(scope);
        List<AuthenticatorDescription> authenticatorDescriptions = new ArrayList<>();
        synchronized (userAccounts.lock) {
            for (BAccount account : userAccounts.accounts) {
                AuthenticatorInfo authenticatorInfo = mAuthenticatorCache.authenticators.get(account.account.type);
                if (authenticatorInfo != null) {
                    authenticatorDescriptions.add(authenticatorInfo.desc);
                }
            }
        }
        return authenticatorDescriptions.toArray(new AuthenticatorDescription[]{});
    }

    @Override
    public Account[] getAccountsForPackage(String packageName, int uid, int userId) throws RemoteException {
        AccountScope scope = captureCallerScope(userId);
        validateTargetPackage(scope, packageName);
        if (BUserHandle.getAppId(uid) != mPms.getAppId(packageName)) {
            throw new SecurityException("Target package UID does not match virtual PackageManager");
        }
        BUserAccounts userAccounts = getUserAccounts(scope);
        List<Account> accounts = new ArrayList<>();
        synchronized (userAccounts.lock) {
            for (BAccount account : userAccounts.accounts) {
                Integer visibility = account.visibility.get(packageName);
                if (visibility != null && visibility == AccountManager.VISIBILITY_VISIBLE) {
                    accounts.add(account.account);
                }
            }
        }
        return accounts.toArray(new Account[]{});
    }

    @Override
    public Account[] getAccountsByTypeForPackage(String type, String packageName, int userId) throws RemoteException {
        AccountScope scope = captureCallerScope(userId);
        validateTargetPackage(scope, packageName);
        BUserAccounts userAccounts = getUserAccounts(scope);
        List<Account> accounts = new ArrayList<>();
        synchronized (userAccounts.lock) {
            for (BAccount account : userAccounts.accounts) {
                if (account.account.type.equals(type)) {
                    Integer visibility = account.visibility.get(packageName);
                    if (visibility != null && visibility == AccountManager.VISIBILITY_VISIBLE) {
                        accounts.add(account.account);
                    }
                }
            }
        }
        return accounts.toArray(new Account[]{});
    }

    @Override
    public Account[] getAccountsAsUser(String accountType, int userId) throws RemoteException {
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts userAccounts = getUserAccounts(scope);
        List<Account> accounts = new ArrayList<>();
        synchronized (userAccounts.lock) {
            for (BAccount account : userAccounts.accounts) {
                if (account.account.type.equals(accountType)) {
                    accounts.add(account.account);
                }
            }
        }
        return accounts.toArray(new Account[]{});
    }

    @Override
    public void getAccountByTypeAndFeatures(IAccountManagerResponse response, String accountType, String[] features, int userId) throws RemoteException {
        if (response == null) throw new IllegalArgumentException("response is null");
        if (accountType == null) throw new IllegalArgumentException("accountType is null");

        AccountScope scope = captureCallerScope(userId);
        String opPackageName = scope.key.virtualPackageName;
        BUserAccounts userAccounts = getUserAccounts(scope);
        if (ArrayUtils.isEmpty(features)) {
            Account[] accountsWithManagedNotVisible = getAccountsFromCache(
                    userAccounts, accountType, opPackageName,
                    true );
            handleGetAccountsResult(
                    response, accountsWithManagedNotVisible, opPackageName, scope);
            return;
        }

        IAccountManagerResponse retrieveAccountsResponse =
                new IAccountManagerResponse.Stub() {
                    @Override
                    public void onResult(Bundle value) throws RemoteException {
                        Parcelable[] parcelables = value.getParcelableArray(
                                AccountManager.KEY_ACCOUNTS);
                        Account[] accounts = new Account[parcelables.length];
                        for (int i = 0; i < parcelables.length; i++) {
                            accounts[i] = (Account) parcelables[i];
                        }
                        handleGetAccountsResult(
                                response, accounts, opPackageName, scope);
                    }

                    @Override
                    public void onError(int errorCode, String errorMessage)
                            throws RemoteException {
                        
                    }
                };
        new GetAccountsByTypeAndFeatureSession(
                scope,
                userAccounts,
                retrieveAccountsResponse,
                accountType,
                features,
                userId,
                opPackageName,
                true ).bind();
    }

    @Override
    public void getAccountsByFeatures(IAccountManagerResponse response, String type, String[] features, int userId) throws RemoteException {
        if (response == null) throw new IllegalArgumentException("response is null");
        if (type == null) throw new IllegalArgumentException("accountType is null");

        AccountScope scope = captureCallerScope(userId);
        String opPackageName = scope.key.virtualPackageName;
        BUserAccounts userAccounts = getUserAccounts(scope);
        if (features == null || features.length == 0) {
            Account[] accounts = getAccountsFromCache(userAccounts, type,
                    opPackageName, false);
            Bundle result = new Bundle();
            result.putParcelableArray(AccountManager.KEY_ACCOUNTS, accounts);
            onResult(response, result);
            return;
        }
        new GetAccountsByTypeAndFeatureSession(
                scope,
                userAccounts,
                response,
                type,
                features,
                userId,
                opPackageName,
                false ).bind();
    }

    @Override
    public boolean addAccountExplicitly(Account account, String password, Bundle extras, int userId) throws RemoteException {
        return addAccountExplicitlyWithVisibility(account, password, extras, null, userId);
    }

    @Override
    public void removeAccountAsUser(IAccountManagerResponse response, Account account, boolean expectActivityLaunch, int userId) throws RemoteException {
        Preconditions.checkArgument(account != null, "account cannot be null");
        Preconditions.checkArgument(response != null, "response cannot be null");
        
        
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        new RemoveAccountSession(scope, accounts, response, account, expectActivityLaunch).bind();
    }

    @Override
    public boolean removeAccountExplicitly(Account account, int userId) throws RemoteException {
        final int callingUid = Binder.getCallingUid();
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, "removeAccountExplicitly: " + account
                    + ", caller's uid " + callingUid
                    + ", pid " + Binder.getCallingPid());
        }
        if (account == null) {
            
            Log.e(TAG, "account is null");
            return false;
        }
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        return removeAccountInternal(scope, accounts, account);
    }

    @Override
    public void copyAccountToUser(IAccountManagerResponse response, Account account,
                                  int userFrom, int userTo) throws RemoteException {
        throw new SecurityException(
                "copyAccountToUser requires the explicit internal composite-owner capability");
    }

    @Override
    public void invalidateAuthToken(String accountType, String authToken, int userId) throws RemoteException {
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        if (accountType == null || authToken == null) {
            return;
        }
        ArrayList<Account> scopedAccounts = new ArrayList<>();
        commitScopeMutation(scope, accounts, bucket ->
                AccountTokenOperations.invalidatePersistentAuthTokens(
                        bucket, accountType, authToken, scopedAccounts));
        // Invalidate custom-token cache entries even where only the transient
        // cache (rather than the persisted authTokens map) contains this token.
        synchronized (mTokenCaches) {
            Iterator<TokenCache> iterator = mTokenCaches.iterator();
            while (iterator.hasNext()) {
                TokenCache cached = iterator.next();
                boolean matches = false;
                if (cached != null) {
                    for (Account scopedAccount : scopedAccounts) {
                        if (AccountTokenOperations.matchesCacheInvalidation(
                                cached, scope.key.virtualPackageName,
                                scope.key.virtualUserId, scopedAccount,
                                accountType, authToken)) {
                            matches = true;
                            break;
                        }
                    }
                }
                if (matches) {
                    iterator.remove();
                }
            }
        }
    }

    @Override
    public String peekAuthToken(Account account, String authTokenType, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        Objects.requireNonNull(authTokenType, "authTokenType cannot be null");
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        if (accounts == null)
            return null;
        synchronized (accounts.lock) {
            return accounts.getAuthToken(account).get(authTokenType);
        }
    }

    @Override
    public void setAuthToken(Account account, String authTokenType, String authToken, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        Objects.requireNonNull(authTokenType, "authTokenType cannot be null");
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        commitScopeMutation(scope, accounts, bucket -> {
            BAccount entry = bucket.getAccount(account);
            if (entry == null) {
                throw new IllegalArgumentException("Account does not exist in this composite scope");
            }
            entry.authTokens.put(authTokenType, authToken);
            return true;
        });
    }

    @Override
    public void setPassword(Account account, String password, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        commitScopeMutation(scope, accounts, bucket -> {
            BAccount entry = bucket.getAccount(account);
            if (entry == null) {
                throw new IllegalArgumentException("Account does not exist in this composite scope");
            }
            entry.password = password;
            entry.authTokens.clear();
            return true;
        });
        synchronized (mTokenCaches) {
            Iterator<TokenCache> iterator = mTokenCaches.iterator();
            while (iterator.hasNext()) {
                TokenCache next = iterator.next();
                if (next != null
                        && scope.key.virtualPackageName.equals(next.packageName)
                        && next.userId == scope.key.virtualUserId
                        && account.equals(next.account)) {
                    iterator.remove();
                }
            }
        }
    }

    @Override
    public void clearPassword(Account account, int userId) throws RemoteException {
        setPassword(account, null, userId);
    }

    @Override
    public void setUserData(Account account, String key, String value, int userId) throws RemoteException {
        if (key == null) throw new IllegalArgumentException("key is null");
        if (account == null) throw new IllegalArgumentException("account is null");
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        commitScopeMutation(scope, accounts, bucket -> {
            BAccount entry = bucket.getAccount(account);
            if (entry == null) {
                throw new IllegalArgumentException("Account does not exist in this composite scope");
            }
            entry.accountUserData.put(key, value);
            return true;
        });
    }

    @Override
    public void updateAppPermission(Account account, String authTokenType,
                                    int uid, boolean value) throws RemoteException {
        throw new UnsupportedOperationException(
                "updateAppPermission is fail-closed and unsupported");
    }

    @Override
    public void getAuthToken(IAccountManagerResponse response, Account account, String authTokenType, boolean notifyOnAuthFailure, boolean expectActivityLaunch, Bundle loginOptions, int userId) throws RemoteException {
        Preconditions.checkArgument(response != null, "response cannot be null");
        try {
            if (account == null) {
                Slog.w(TAG, "getAuthToken called with null account");
                response.onError(AccountManager.ERROR_CODE_BAD_ARGUMENTS, "account is null");
                return;
            }
            if (authTokenType == null) {
                Slog.w(TAG, "getAuthToken called with null authTokenType");
                response.onError(AccountManager.ERROR_CODE_BAD_ARGUMENTS, "authTokenType is null");
                return;
            }
        } catch (RemoteException e) {
            Slog.w(TAG, "Failed to report error back to the client." + e);
            return;
        }
        final AccountScope scope = captureCallerScope(userId);
        final BUserAccounts accounts = getUserAccounts(scope);
        AuthenticatorInfo authenticatorInfo = mAuthenticatorCache.authenticators.get(account.type);

        final boolean customTokens =
                authenticatorInfo != null && authenticatorInfo.desc.customTokens;

        
        final String callerPkg = scope.key.virtualPackageName;
        final Bundle trustedOptions = AccountScopeOptions.buildTrustedOptions(
                scope, loginOptions, notifyOnAuthFailure);

        
        
        if (!customTokens) {
            String authToken = readAuthTokenInternal(accounts, account, authTokenType);
            if (authToken != null) {
                Bundle result = new Bundle();
                result.putString(AccountManager.KEY_AUTHTOKEN, authToken);
                result.putString(AccountManager.KEY_ACCOUNT_NAME, account.name);
                result.putString(AccountManager.KEY_ACCOUNT_TYPE, account.type);
                onResult(response, result);
                return;
            }
        }

        if (customTokens) {
            
            String token = readCachedTokenInternal(
                    scope, accounts, account, authTokenType);
            if (token != null) {
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, "getAuthToken: cache hit ofr custom token authenticator.");
                }
                Bundle result = new Bundle();
                result.putString(AccountManager.KEY_AUTHTOKEN, token);
                result.putString(AccountManager.KEY_ACCOUNT_NAME, account.name);
                result.putString(AccountManager.KEY_ACCOUNT_TYPE, account.type);
                onResult(response, result);
                return;
            }
        }

        new Session(
                scope,
                accounts,
                response,
                account.type,
                expectActivityLaunch,
                false ,
                account.name,
                false ) {
            @Override
            protected String toDebugString(long now) {
                trustedOptions.keySet();
                return super.toDebugString(now) + ", getAuthToken"
                        + ", " + account.toString()
                        + ", authTokenType " + authTokenType
                        + ", loginOptions " + trustedOptions
                        + ", notifyOnAuthFailure " + notifyOnAuthFailure;
            }

            @Override
            public void run() throws RemoteException {
                
                
                mAuthenticator.getAuthToken(this, account, authTokenType, trustedOptions);
            }

            @Override
            protected void handleResultInScope(Bundle result) {
                if (result != null) {
                    String authToken = result.getString(AccountManager.KEY_AUTHTOKEN);
                    if (authToken != null) {
                        String name = result.getString(AccountManager.KEY_ACCOUNT_NAME);
                        String type = result.getString(AccountManager.KEY_ACCOUNT_TYPE);
                        if (TextUtils.isEmpty(type) || TextUtils.isEmpty(name)) {
                            onError(AccountManager.ERROR_CODE_INVALID_RESPONSE,
                                    "the type and name should not be empty");
                            return;
                        }
                        Account resultAccount = new Account(name, type);
                        if (!customTokens) {
                            if (!AccountScopeResolver.isCurrent(scope)) {
                                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                                        "stale AccountScope rejected before token persistence");
                                return;
                            }
                            saveAuthTokenToDatabase(
                                    scope, mAccounts, resultAccount, authTokenType, authToken);
                        }
                        long expiryMillis = result.getLong(
                                AbstractAccountAuthenticator.KEY_CUSTOM_TOKEN_EXPIRY, 0L);
                        if (customTokens
                                && expiryMillis > System.currentTimeMillis()) {
                            if (!AccountScopeResolver.isCurrent(scope)) {
                                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                                        "stale AccountScope rejected before custom-token cache insert");
                                return;
                            }
                            saveCachedToken(
                                    scope, mAccounts, account, authTokenType,
                                    authToken, expiryMillis);
                        }
                    }

                    Intent intent = result.getParcelable(AccountManager.KEY_INTENT);
                    if (intent != null && notifyOnAuthFailure && !customTokens) {





                    }
                }
                super.handleResultInScope(result);
            }
        }.bind();
    }

    @Override
    public void addAccount(IAccountManagerResponse response, String accountType, String authTokenType, String[] requiredFeatures, boolean expectActivityLaunch, Bundle optionsIn, int userId) throws RemoteException {
        if (response == null) throw new IllegalArgumentException("response is null");
        if (accountType == null) throw new IllegalArgumentException("accountType is null");



        final Bundle options = (optionsIn == null) ? new Bundle() : optionsIn;



        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        new Session(scope, accounts, response, accountType, expectActivityLaunch,
                true , null ,
                false , true ) {
            @Override
            public void run() throws RemoteException {
                mAuthenticator.addAccount(this, mAccountType, authTokenType, requiredFeatures,
                        options);
            }

            @Override
            protected String toDebugString(long now) {
                return super.toDebugString(now) + ", addAccount"
                        + ", accountType " + accountType
                        + ", requiredFeatures " + Arrays.toString(requiredFeatures);
            }
        }.bind();
    }

    @Override
    public void addAccountAsUser(IAccountManagerResponse response, String accountType,
                                 String authTokenType, String[] requiredFeatures,
                                 boolean expectActivityLaunch, Bundle options, int userId)
            throws RemoteException {
        throw new UnsupportedOperationException(
                "addAccountAsUser is fail-closed and unsupported");
    }

    @Override
    public void updateCredentials(IAccountManagerResponse response, Account account,
                                   String authTokenType, boolean expectActivityLaunch,
                                   Bundle loginOptions, int userId) throws RemoteException {
        if (response == null) throw new IllegalArgumentException("response is null");
        if (account == null) throw new IllegalArgumentException("account is null");

        // Capture the caller before clearing Binder identity for authenticator binding.
        final AccountScope scope = captureCallerScope(userId);
        final BUserAccounts accounts = getUserAccounts(scope);
        final Bundle trustedOptions = loginOptions == null
                ? new Bundle() : new Bundle(loginOptions);
        final String suppliedPackage =
                trustedOptions.getString(AccountManager.KEY_ANDROID_PACKAGE_NAME);
        if (suppliedPackage != null
                && !scope.key.virtualPackageName.equals(suppliedPackage)) {
            throw new SecurityException(
                    "Caller package in update options does not match Binder identity");
        }
        trustedOptions.putString(
                AccountManager.KEY_ANDROID_PACKAGE_NAME, scope.key.virtualPackageName);
        trustedOptions.putInt(
                AccountManager.KEY_CALLER_UID, scope.processSnapshot.callingUid);
        trustedOptions.putInt(
                AccountManager.KEY_CALLER_PID, scope.processSnapshot.callingPid);

        long identityToken = clearCallingIdentity();
        try {
            new Session(scope, accounts, response, account.type, expectActivityLaunch,
                    true, account.name, false, true) {
                @Override
                public void run() throws RemoteException {
                    mAuthenticator.updateCredentials(
                            this, account, authTokenType, trustedOptions);
                }

                @Override
                protected String toDebugString(long now) {
                    return super.toDebugString(now) + ", updateCredentials"
                            + ", " + account
                            + ", authTokenType " + authTokenType;
                }
            }.bind();
        } finally {
            restoreCallingIdentity(identityToken);
        }
    }

    @Override
    public void editProperties(IAccountManagerResponse response, String accountType, boolean expectActivityLaunch, int userId) throws RemoteException {
        if (response == null) throw new IllegalArgumentException("response is null");
        if (accountType == null) throw new IllegalArgumentException("accountType is null");

        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        new Session(scope, accounts, response, accountType, expectActivityLaunch,
                true , null ,
                false ) {
            @Override
            public void run() throws RemoteException {
                mAuthenticator.editProperties(this, mAccountType);
            }
            @Override
            protected String toDebugString(long now) {
                return super.toDebugString(now) + ", editProperties"
                        + ", accountType " + accountType;
            }
        }.bind();
    }

    @Override
    public void confirmCredentialsAsUser(IAccountManagerResponse response, Account account,
                                         Bundle options, boolean expectActivityLaunch, int userId)
            throws RemoteException {
        throw new UnsupportedOperationException(
                "confirmCredentialsAsUser is fail-closed and unsupported");
    }

    @Override
    public boolean accountAuthenticated(Account account, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts userAccounts = getUserAccounts(scope);
        if (userAccounts == null)
            return false;
        return updateLastAuthenticatedTime(scope, userAccounts, account);
    }

    @Override
    public void getAuthTokenLabel(IAccountManagerResponse response, String accountType, String authTokenType, int userId) throws RemoteException {
        Preconditions.checkArgument(accountType != null, "accountType cannot be null");
        Preconditions.checkArgument(authTokenType != null, "authTokenType cannot be null");



        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        new Session(scope, accounts, response, accountType, false ,
                false ,  null ,
                false ) {
            @Override
            protected String toDebugString(long now) {
                return super.toDebugString(now) + ", getAuthTokenLabel"
                        + ", " + accountType
                        + ", authTokenType " + authTokenType;
            }

            @Override
            public void run() throws RemoteException {
                mAuthenticator.getAuthTokenLabel(this, authTokenType);
            }

            @Override
            protected void handleResultInScope(Bundle result) {
                if (result != null) {
                    String label = result.getString(AccountManager.KEY_AUTH_TOKEN_LABEL);
                    Bundle bundle = new Bundle();
                    bundle.putString(AccountManager.KEY_AUTH_TOKEN_LABEL, label);
                    super.handleResultInScope(bundle);
                } else {
                    super.handleResultInScope(result);
                }
            }
        }.bind();
    }

    @Override
    public Map getPackagesAndVisibilityForAccount(Account account, int userId)
            throws RemoteException {
        throw new UnsupportedOperationException(
                "getPackagesAndVisibilityForAccount is fail-closed and unsupported");
    }

    protected void saveCachedToken(AccountScope scope, BUserAccounts accounts,
                                    Account account, String tokenType,
                                    String token, long expiryMillis) {
        if (scope == null || accounts == null || account == null
                || tokenType == null || token == null) {
            throw new IllegalArgumentException("Invalid composite custom-token cache entry");
        }
        try {
            AccountScopeAdmission.runWithSystemLease(scope, () -> {
                if (!AccountScopeResolver.isCurrent(scope)
                        || accounts.userId != scope.key.virtualUserId) {
                    throw new SecurityException(
                            "Stale AccountScope cannot populate TokenCache");
                }
                TokenCache cache = new TokenCache(
                        scope.key.virtualUserId, account, scope.key.virtualPackageName,
                        tokenType, token, expiryMillis);
                synchronized (mTokenCaches) {
                    // Replace only the exact (package,user,account,type) cache slot.
                    Iterator<TokenCache> iterator = mTokenCaches.iterator();
                    while (iterator.hasNext()) {
                        TokenCache previous = iterator.next();
                        if (previous.userId == cache.userId
                                && previous.packageName.equals(cache.packageName)
                                && previous.account.equals(cache.account)
                                && previous.authTokenType.equals(cache.authTokenType)) {
                            iterator.remove();
                        }
                    }
                    mTokenCaches.add(cache);
                }
                return null;
            });
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException(
                    "Could not admit composite custom-token cache write", failure);
        }
    }

    protected String readCachedTokenInternal(AccountScope scope, BUserAccounts accounts,
                                             Account account, String tokenType) {
        if (scope == null || accounts == null || account == null || tokenType == null
                || !AccountScopeResolver.isCurrent(scope)
                || accounts.userId != scope.key.virtualUserId) {
            return null;
        }
        long nowTime = System.currentTimeMillis();
        synchronized (mTokenCaches) {
            Iterator<TokenCache> iterator = mTokenCaches.iterator();
            while (iterator.hasNext()) {
                TokenCache next = iterator.next();
                if (next.userId == scope.key.virtualUserId
                        && next.account.equals(account)
                        && next.authTokenType.equals(tokenType)
                        && next.packageName.equals(scope.key.virtualPackageName)) {
                    if (next.expiryEpochMillis > nowTime) {
                        return next.authToken;
                    }
                    iterator.remove();
                }
            }
        }
        return null;
    }

    protected String readAuthTokenInternal(BUserAccounts accounts, Account account,
                                           String authTokenType) {
        if (accounts == null)
            return null;
        
        synchronized (accounts.lock) {
            Map<String, String> authToken = accounts.getAuthToken(account);
            return authToken.get(authTokenType);
        }
    }

    private void completeCloningAccount(IAccountManagerResponse response,
                                        Bundle accountCredentials, Account account,
                                        BUserAccounts targetUser, int parentUserId) {
        throw new SecurityException(
                "Account cloning requires an explicit internal composite-owner capability");
    }

    public Account[] getAccounts(int userId, String opPackageName) {
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts userAccounts = getUserAccounts(scope);
        return userAccounts.accounts.toArray(new Account[]{});
    }

    @Override
    public boolean addAccountExplicitlyWithVisibility(Account account, String password,
                                                      Bundle extras, Map packageToVisibility, int userId) {
        
        
        AccountScope scope = captureCallerScope(userId);
        BUserAccounts accounts = getUserAccounts(scope);
        return addAccountInternal(scope, accounts, account, password, extras,
                (Map<String, Integer>) packageToVisibility);
    }

    @Override
    public boolean setAccountVisibility(Account account, String packageName, int newVisibility, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        Objects.requireNonNull(packageName, "packageName cannot be null");
        AccountScope scope = captureCallerScope(userId);
        validateTargetPackage(scope, packageName);
        BUserAccounts userAccounts = getUserAccounts(scope);
        if (userAccounts == null)
            return false;
        return commitScopeMutation(scope, userAccounts, bucket ->
                setAccountVisibility(account, packageName, newVisibility, bucket));
    }

    @Override
    public int getAccountVisibility(Account account, String packageName, int userId) throws RemoteException {
        Objects.requireNonNull(account, "account cannot be null");
        Objects.requireNonNull(packageName, "packageName cannot be null");
        AccountScope scope = captureCallerScope(userId);
        if (!AccountManager.PACKAGE_NAME_KEY_LEGACY_VISIBLE.equals(packageName)
                && !AccountManager.PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE.equals(packageName)) {
            validateTargetPackage(scope, packageName);
        }
        BUserAccounts accounts = getUserAccounts(scope);
        if (AccountManager.PACKAGE_NAME_KEY_LEGACY_VISIBLE.equals(packageName)) {
            int visibility = getAccountVisibilityFromCache(account, packageName, accounts);
            if (AccountManager.VISIBILITY_UNDEFINED != visibility) {
                return visibility;
            } else {
                return AccountManager.VISIBILITY_USER_MANAGED_VISIBLE;
            }
        }
        if (AccountManager.PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE.equals(packageName)) {
            int visibility = getAccountVisibilityFromCache(account, packageName, accounts);
            if (AccountManager.VISIBILITY_UNDEFINED != visibility) {
                return visibility;
            } else {
                return AccountManager.VISIBILITY_USER_MANAGED_NOT_VISIBLE;
            }
        }
        return resolveAccountVisibility(account, packageName, accounts);
    }

    @Override
    public Map getAccountsAndVisibilityForPackage(String packageName, String accountType, int userId) throws RemoteException {
        Map<Account, Integer> hashMap = new HashMap<>();
        AccountScope scope = captureCallerScope(userId);
        validateTargetPackage(scope, packageName);
        BUserAccounts userAccounts = getUserAccounts(scope);
        synchronized (userAccounts.lock) {
            for (BAccount account : userAccounts.accounts) {
                if (account.account.type.equals(accountType)) {
                    Integer integer = userAccounts.getVisibility(account.account).get(packageName);
                    if (integer != null)
                        hashMap.put(account.account, integer);
                }
            }
        }
        return hashMap;
    }

    @Override
    public void registerAccountListener(String[] accountTypes, String opPackageName, int userId)
            throws RemoteException {
        throw new UnsupportedOperationException(
                "registerAccountListener is fail-closed and unsupported");
    }

    @Override
    public void unregisterAccountListener(String[] accountTypes, String opPackageName, int userId)
            throws RemoteException {
        throw new UnsupportedOperationException(
                "unregisterAccountListener is fail-closed and unsupported");
    }

    /**
     * Purges all AccountManager-owned composite state for one DELETING virtual
     * user. Legacy numeric-only accounts.conf is deliberately not opened.
     */
    public boolean removeUserForDeletion(int userId, long timeoutMillis) {
        if (userId < 0 || timeoutMillis <= 0L
                || !mCompositeStoreReady || mCompositeAccountStore == null
                || !BUserManagerService.get().isDeletionInProgress(userId)) {
            return false;
        }

        List<Session> targetSessions = new ArrayList<>();
        synchronized (mSessions) {
            for (Session session : mSessions.values()) {
                if (session != null && session.mScope != null
                        && session.mScope.key.virtualUserId == userId) {
                    targetSessions.add(session);
                }
            }
        }

        // Session close/unbind/response delivery must not run while holding
        // mSessions, mCompositeTransactionLock or account-map locks.
        for (Session session : targetSessions) {
            try {
                session.cancelForUserDeletion();
            } catch (RuntimeException failure) {
                Slog.e(TAG, "Could not cancel target-user AccountManager Session", failure);
                return false;
            }
        }
        if (!awaitSessionsClosedForUser(userId, timeoutMillis)) {
            return false;
        }

        synchronized (mCompositeTransactionLock) {
            try {
                // removeUser() performs one atomic candidate commit and
                // independently reloads/decodes the committed bytes.
                mCompositeAccountStore.removeUser(userId);
                Map<AccountScopeKey, BUserAccounts> persisted =
                        mCompositeAccountStore.loadAll();
                for (AccountScopeKey key : persisted.keySet()) {
                    if (key.virtualUserId == userId) {
                        return false;
                    }
                }

                // Only publish the in-memory purge after durable readback.
                synchronized (mScopedAccountsLock) {
                    Iterator<Map.Entry<AccountScopeKey, BUserAccounts>> entries =
                            mScopedUserAccountsMap.entrySet().iterator();
                    while (entries.hasNext()) {
                        Map.Entry<AccountScopeKey, BUserAccounts> entry = entries.next();
                        if (entry.getKey().virtualUserId == userId) {
                            entries.remove();
                        }
                    }
                }
                synchronized (mTokenCaches) {
                    Iterator<TokenCache> caches = mTokenCaches.iterator();
                    while (caches.hasNext()) {
                        TokenCache cache = caches.next();
                        if (cache != null && cache.belongsToVirtualUser(userId)) {
                            caches.remove();
                        }
                    }
                }
            } catch (IOException | RuntimeException failure) {
                Slog.e(TAG, "Composite AccountManager user purge failed closed", failure);
                return false;
            }
        }

        synchronized (mScopedAccountsLock) {
            for (AccountScopeKey key : mScopedUserAccountsMap.keySet()) {
                if (key.virtualUserId == userId) {
                    return false;
                }
            }
        }
        synchronized (mTokenCaches) {
            for (TokenCache cache : mTokenCaches) {
                if (cache != null && cache.belongsToVirtualUser(userId)) {
                    return false;
                }
            }
        }
        return !hasSessionsForUser(userId);
    }

    private boolean awaitSessionsClosedForUser(int userId, long timeoutMillis) {
        long deadline = System.nanoTime()
                + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (hasSessionsForUser(userId)) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0L) {
                return false;
            }
            try {
                Thread.sleep(Math.min(10L,
                        Math.max(1L, java.util.concurrent.TimeUnit.NANOSECONDS
                                .toMillis(remaining))));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private boolean hasSessionsForUser(int userId) {
        synchronized (mSessions) {
            for (Session session : mSessions.values()) {
                if (session != null && session.mScope != null
                        && session.mScope.key.virtualUserId == userId) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean addAccountInternal(AccountScope scope, BUserAccounts accounts,
                                       Account account, String password, Bundle extras,
                                       Map<String, Integer> packageToVisibility) {
        if (scope == null || accounts == null || account == null) {
            return false;
        }
        if (packageToVisibility != null) {
            for (String targetPackage : packageToVisibility.keySet()) {
                validateTargetPackage(scope, targetPackage);
            }
        }
        return commitScopeMutation(scope, accounts, bucket -> {
            if (bucket.getAccount(account) != null) {
                return false;
            }
            BAccount entry = bucket.addAccount(account);
            entry.password = password;
            if (extras != null) {
                for (String key : extras.keySet()) {
                    entry.insertExtra(key, extras.getString(key));
                }
            }
            if (packageToVisibility != null) {
                entry.visibility.putAll(packageToVisibility);
            }
            return true;
        });
    }

    private boolean setAccountVisibility(Account account, String packageName, int newVisibility, BUserAccounts accounts) {
        synchronized (accounts.lock) {
            BAccount bAccount = accounts.getAccount(account);
            if (bAccount == null)
                return false;

            bAccount.visibility.put(packageName, newVisibility);
            return true;
        }
    }

    protected Account[] getAccountsFromCache(BUserAccounts userAccounts, String accountType, String callingPackage, boolean includeManagedNotVisible) {
        if (accountType != null) {
            Account[] accounts;
            synchronized (userAccounts.lock) {
                accounts = userAccounts.getAccountsByType(accountType);
            }
            if (accounts == null) {
                return EMPTY_ACCOUNT_ARRAY;
            } else {
                return filterAccounts(userAccounts, Arrays.copyOf(accounts, accounts.length), callingPackage, includeManagedNotVisible);
            }
        } else {
            Account[] accountsArray;
            synchronized (userAccounts.lock) {
                accountsArray = userAccounts.toAccounts();
            }
            if (accountsArray.length == 0) {
                return EMPTY_ACCOUNT_ARRAY;
            }
            return filterAccounts(userAccounts, accountsArray, callingPackage,
                    includeManagedNotVisible);
        }
    }

    @NonNull
    private Account[] filterAccounts(BUserAccounts accounts, Account[] unfiltered, String callingPackage, boolean includeManagedNotVisible) {
        Map<Account, Integer> firstPass = new LinkedHashMap<>();
        for (Account account : unfiltered) {
            int visibility = resolveAccountVisibility(account, callingPackage, accounts);
            if ((visibility == AccountManager.VISIBILITY_VISIBLE
                    || visibility == AccountManager.VISIBILITY_USER_MANAGED_VISIBLE)
                    || (includeManagedNotVisible
                    && (visibility
                    == AccountManager.VISIBILITY_USER_MANAGED_NOT_VISIBLE))) {
                firstPass.put(account, visibility);
            }
        }





        return firstPass.keySet().toArray(new Account[]{});
    }

    
    private Integer resolveAccountVisibility(Account account, @NonNull String packageName,
                                             BUserAccounts accounts) {
        if (accounts == null) {
            return AccountManager.VISIBILITY_NOT_VISIBLE;
        }
        BAccount bAccount = accounts.getAccount(account);
        if (bAccount == null) {
            return AccountManager.VISIBILITY_NOT_VISIBLE;
        }

        
        int visibility = getAccountVisibilityFromCache(account, packageName, accounts);
        if (AccountManager.VISIBILITY_UNDEFINED != visibility) {
            return visibility;
        }
        return AccountManager.VISIBILITY_NOT_VISIBLE;
    }

    
    private int getAccountVisibilityFromCache(Account account, String packageName,
                                              BUserAccounts accounts) {
        synchronized (accounts.lock) {
            Map<String, Integer> accountVisibility =
                    getPackagesAndVisibilityForAccountLocked(account, accounts);
            Integer visibility = accountVisibility.get(packageName);
            return visibility != null ? visibility : AccountManager.VISIBILITY_UNDEFINED;
        }
    }

    private @NonNull
    Map<String, Integer> getPackagesAndVisibilityForAccountLocked(Account account,
                                                                  BUserAccounts accounts) {
        return accounts.getVisibility(account);
    }

    private void handleGetAccountsResult(
            IAccountManagerResponse response,
            Account[] accounts,
            String callingPackage,
            AccountScope scope) {

        if (needToStartChooseAccountActivity(accounts, callingPackage, scope)) {

            return;
        }
        if (accounts.length == 1) {
            Bundle bundle = new Bundle();
            bundle.putString(AccountManager.KEY_ACCOUNT_NAME, accounts[0].name);
            bundle.putString(AccountManager.KEY_ACCOUNT_TYPE, accounts[0].type);
            onResult(response, bundle);
            return;
        }
        
        onResult(response, new Bundle());
    }

    private boolean needToStartChooseAccountActivity(
            Account[] accounts, String callingPackage, AccountScope scope) {
        if (accounts.length < 1) return false;
        if (accounts.length > 1) return true;
        if (scope == null || !AccountScopeResolver.isCurrent(scope)) {
            return true;
        }
        Account account = accounts[0];
        BUserAccounts userAccounts = getUserAccounts(scope);
        int visibility = resolveAccountVisibility(account, callingPackage, userAccounts);
        if (visibility == AccountManager.VISIBILITY_USER_MANAGED_NOT_VISIBLE) return true;
        return false;
    }

    private String readUserDataInternal(BUserAccounts accounts, Account account, String key) {
        if (accounts == null)
            return null;
        synchronized (accounts.lock) {
            Map<String, String> accountUserData = accounts.getAccountUserData(account);
            return accountUserData.get(key);
        }
    }

    public String readPasswordInternal(BUserAccounts accounts, Account account) {
        if (accounts == null)
            return null;
        synchronized (accounts.lock) {
            BAccount bAccount = accounts.getAccount(account);
            if (bAccount == null)
                return null;
            return bAccount.password;
        }
    }

    private boolean isAccountPresentInScope(
            AccountScope scope, String accountName, String accountType) {
        if (scope == null || !AccountScopeResolver.isCurrent(scope)) {
            return false;
        }
        BUserAccounts userAccounts = getUserAccounts(scope);
        synchronized (userAccounts.lock) {
            return userAccounts.getAccount(new Account(accountName, accountType)) != null;
        }
    }

    private boolean removeAccountInternal(AccountScope scope,
                                          BUserAccounts accounts, Account account) {
        if (scope == null || accounts == null || account == null) {
            return false;
        }
        return commitScopeMutation(scope, accounts, bucket -> bucket.delAccount(account));
    }

    private class RemoveAccountSession extends Session {
        final Account mAccount;
        public RemoveAccountSession(AccountScope scope, BUserAccounts accounts,
                                    IAccountManagerResponse response, Account account,
                                    boolean expectActivityLaunch) {
            super(scope, accounts, response, account.type, expectActivityLaunch,
                    true , account.name,
                    false );
            mAccount = account;
        }

        @Override
        protected String toDebugString(long now) {
            return super.toDebugString(now) + ", removeAccount"
                    + ", account " + mAccount;
        }

        @Override
        public void run() throws RemoteException {
            mAuthenticator.getAccountRemovalAllowed(this, mAccount);
        }

        @Override
        protected void handleResultInScope(Bundle result) {
            if (result != null && result.containsKey(AccountManager.KEY_BOOLEAN_RESULT)
                    && !result.containsKey(AccountManager.KEY_INTENT)) {
                final boolean removalAllowed = result.getBoolean(AccountManager.KEY_BOOLEAN_RESULT);
                if (removalAllowed) {
                    if (!isScopeCurrent()) {
                        onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                                "AccountScope expired before account removal");
                        return;
                    }
                    removeAccountInternal(mScope, mAccounts, mAccount);
                }
                IAccountManagerResponse response = getResponseAndClose();
                if (response != null) {
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, getClass().getSimpleName() + " calling onResult() on response "
                                + response);
                    }
                    try {
                        response.onResult(result);
                    } catch (RemoteException e) {
                        Slog.e(TAG, "Error calling onResult()", e);
                    }
                }
            }
            super.handleResultInScope(result);
        }
    }

    private class GetAccountsByTypeAndFeatureSession extends Session {
        private final String[] mFeatures;
        private volatile Account[] mAccountsOfType = null;
        private volatile ArrayList<Account> mAccountsWithFeatures = null;
        private volatile int mCurrentAccount = 0;
        private final int mUserId;
        private final String mPackageName;
        private final boolean mIncludeManagedNotVisible;

        public GetAccountsByTypeAndFeatureSession(
                AccountScope scope,
                BUserAccounts accounts,
                IAccountManagerResponse response,
                String type,
                String[] features,
                int userId,
                String packageName,
                boolean includeManagedNotVisible) {
            super(scope, accounts, response, type, false ,
                    true , null ,
                    false );
            mUserId = userId;
            mFeatures = features;
            mPackageName = packageName;
            mIncludeManagedNotVisible = includeManagedNotVisible;
        }

        @Override
        public void run() throws RemoteException {
            mAccountsOfType = getAccountsFromCache(mAccounts, mAccountType, mPackageName, mIncludeManagedNotVisible);
            
            mAccountsWithFeatures = new ArrayList<>(mAccountsOfType.length);
            mCurrentAccount = 0;

            checkAccount();
        }

        public void checkAccount() {
            if (mCurrentAccount >= mAccountsOfType.length) {
                sendResult();
                return;
            }

            final IAccountAuthenticator accountAuthenticator = mAuthenticator;
            if (accountAuthenticator == null) {
                
                
                
                
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, "checkAccount: aborting session since we are no longer"
                            + " connected to the authenticator, " + toDebugString());
                }
                return;
            }
            try {
                accountAuthenticator.hasFeatures(this, mAccountsOfType[mCurrentAccount], mFeatures);
            } catch (RemoteException e) {
                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION, "remote exception");
            }
        }

        @Override
        protected void handleResultInScope(Bundle result) {
            if (!isScopeCurrent()) {
                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                        "AccountScope is stale or no longer ACTIVE");
                return;
            }
            mNumResults++;
            if (result == null) {
                onError(AccountManager.ERROR_CODE_INVALID_RESPONSE, "null bundle");
                return;
            }
            if (result.getBoolean(AccountManager.KEY_BOOLEAN_RESULT, false)) {
                mAccountsWithFeatures.add(mAccountsOfType[mCurrentAccount]);
            }
            mCurrentAccount++;
            checkAccount();
        }

        public void sendResult() {
            IAccountManagerResponse response = getResponseAndClose();
            if (response != null) {
                try {
                    Account[] accounts = new Account[mAccountsWithFeatures.size()];
                    for (int i = 0; i < accounts.length; i++) {
                        accounts[i] = mAccountsWithFeatures.get(i);
                    }
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, getClass().getSimpleName() + " calling onResult() on response "
                                + response);
                    }
                    Bundle result = new Bundle();
                    result.putParcelableArray(AccountManager.KEY_ACCOUNTS, accounts);
                    response.onResult(result);
                } catch (RemoteException e) {
                    
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, "failure while notifying response", e);
                    }
                }
            }
        }

        @Override
        protected String toDebugString(long now) {
            return super.toDebugString(now) + ", getAccountsByTypeAndFeatures"
                    + ", " + (mFeatures != null ? TextUtils.join(",", mFeatures) : null);
        }
    }

    private static final class AuthenticatorInfo {
        final AuthenticatorDescription desc;
        final ServiceInfo serviceInfo;

        AuthenticatorInfo(AuthenticatorDescription desc, ServiceInfo info) {
            this.desc = desc;
            this.serviceInfo = info;
        }
    }

    private static final class AuthenticatorCache {
        final Map<String, AuthenticatorInfo> authenticators = new HashMap<>();
    }

    private static AuthenticatorDescription parseAuthenticatorDescription(Resources resources, String packageName,
                                                                          AttributeSet attributeSet) {
        RstyleableStatic rstyleableStatic = BRRstyleable.get();
        TypedArray array = resources.obtainAttributes(attributeSet, rstyleableStatic.AccountAuthenticator());
        try {
            String accountType = array.getString(rstyleableStatic.AccountAuthenticator_accountType());
            int label = array.getResourceId(rstyleableStatic.AccountAuthenticator_label(), 0);
            int icon = array.getResourceId(rstyleableStatic.AccountAuthenticator_icon(), 0);
            int smallIcon = array.getResourceId(rstyleableStatic.AccountAuthenticator_smallIcon(), 0);
            int accountPreferences = array.getResourceId(rstyleableStatic.AccountAuthenticator_accountPreferences(), 0);
            boolean customTokens = array.getBoolean(rstyleableStatic.AccountAuthenticator_customTokens(), false);
            if (TextUtils.isEmpty(accountType)) {
                return null;
            }
            return new AuthenticatorDescription(accountType, packageName, label, icon, smallIcon, accountPreferences,
                    customTokens);
        } finally {
            array.recycle();
        }
    }

    public void loadAuthenticatorCache(String packageName) {
        mAuthenticatorCache.authenticators.clear();
        Intent intent = new Intent(AccountManager.ACTION_AUTHENTICATOR_INTENT);
        if (packageName != null) {
            intent.setPackage(packageName);
        }
        generateServicesMap(
                mPms.queryIntentServices(intent, PackageManager.GET_META_DATA, BUserHandle.USER_ALL),
                mAuthenticatorCache.authenticators, new RegisteredServicesParser());
    }

    private void generateServicesMap(List<ResolveInfo> services, Map<String, AuthenticatorInfo> map,
                                     RegisteredServicesParser accountParser) {
        for (ResolveInfo info : services) {
            XmlResourceParser parser = accountParser.getParser(mContext, info.serviceInfo,
                    AccountManager.AUTHENTICATOR_META_DATA_NAME);
            if (parser != null) {
                try {
                    AttributeSet attributeSet = Xml.asAttributeSet(parser);
                    int type;
                    while ((type = parser.next()) != XmlPullParser.END_DOCUMENT && type != XmlPullParser.START_TAG) {
                        
                    }
                    if (AccountManager.AUTHENTICATOR_ATTRIBUTES_NAME.equals(parser.getName())) {
                        AuthenticatorDescription desc = parseAuthenticatorDescription(
                                accountParser.getResources(mContext, info.serviceInfo.applicationInfo),
                                info.serviceInfo.packageName, attributeSet);
                        if (desc != null) {
                            map.put(desc.type, new AuthenticatorInfo(desc, info.serviceInfo));
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        }
    }

    private abstract class Session extends IAccountAuthenticatorResponse.Stub
            implements IBinder.DeathRecipient, ServiceConnection {
        IAccountManagerResponse mResponse;
        final String mAccountType;
        final boolean mExpectActivityLaunch;
        final long mCreationTime;
        final String mAccountName;
        
        final boolean mAuthDetailsRequired;
        
        
        
        
        final boolean mUpdateLastAuthenticatedTime;

        public int mNumResults = 0;
        private int mNumRequestContinued = 0;
        private int mNumErrors = 0;

        IAccountAuthenticator mAuthenticator = null;

        private final boolean mStripAuthTokenFromResult;
        protected final BUserAccounts mAccounts;
        protected final AccountScope mScope;
        private final AtomicBoolean mTerminal = new AtomicBoolean(false);

        public Session(AccountScope scope, BUserAccounts accounts,
                       IAccountManagerResponse response, String accountType,
                       boolean expectActivityLaunch, boolean stripAuthTokenFromResult,
                       String accountName, boolean authDetailsRequired) {
            this(scope, accounts, response, accountType, expectActivityLaunch,
                    stripAuthTokenFromResult, accountName, authDetailsRequired, false);
        }

        public Session(AccountScope scope, BUserAccounts accounts,
                       IAccountManagerResponse response, String accountType,
                       boolean expectActivityLaunch, boolean stripAuthTokenFromResult,
                       String accountName, boolean authDetailsRequired,
                       boolean updateLastAuthenticatedTime) {
            super();
            if (scope == null || !AccountScopeResolver.isCurrent(scope)) {
                throw new SecurityException("Cannot create Session for a stale AccountScope");
            }
            if (accounts == null || accounts.userId != scope.key.virtualUserId) {
                throw new SecurityException("Session account bucket does not match AccountScope");
            }
            if (accountType == null) throw new IllegalArgumentException("accountType is null");
            mScope = scope;
            mAccounts = accounts;
            mStripAuthTokenFromResult = stripAuthTokenFromResult;
            mResponse = response;
            mAccountType = accountType;
            mExpectActivityLaunch = expectActivityLaunch;
            mCreationTime = SystemClock.elapsedRealtime();
            mAccountName = accountName;
            mAuthDetailsRequired = authDetailsRequired;
            mUpdateLastAuthenticatedTime = updateLastAuthenticatedTime;

            try {
                AccountScopeAdmission.runWithSystemLease(mScope, () -> {
                            synchronized (mSessions) {
                                mSessions.put(toString(), this);
                            }
                            if (response != null) {
                                try {
                                    response.asBinder().linkToDeath(this, 0);
                                } catch (RemoteException e) {
                                    mResponse = null;
                                    binderDied();
                                }
                            }
                            return null;
                        });
            } catch (RuntimeException failure) {
                close();
                throw failure;
            } catch (Exception failure) {
                close();
                throw new IllegalStateException(
                        "Could not register AccountManager Session under admission", failure);
            }
        }

        protected boolean isScopeCurrent() {
            return AccountScopeResolver.isCurrent(mScope);
        }

        void cancelForUserDeletion() {
            IAccountManagerResponse response = null;
            if (mTerminal.compareAndSet(false, true)) {
                response = mResponse;
            }
            close();
            if (response != null) {
                try {
                    response.onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                            "virtual user deletion cancelled this AccountManager Session");
                } catch (RemoteException ignored) {
                    // The client may already be gone; session resources are closed.
                }
            }
        }

        IAccountManagerResponse getResponseAndClose() {
            if (!mTerminal.compareAndSet(false, true)) {
                return null;
            }
            if (mResponse == null) {
                
                return null;
            }
            IAccountManagerResponse response = mResponse;
            close(); 
            return response;
        }

        
        protected boolean checkKeyIntent(int authUid, Intent intent) {
            
            
            if (intent.getClipData() == null) {
                intent.setClipData(ClipData.newPlainText(null, null));
            }
            intent.setFlags(intent.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
            long bid = Binder.clearCallingIdentity();
            try {
                ResolveInfo resolveInfo = mPms.resolveActivity(intent, 0, null, mAccounts.userId);
                if (resolveInfo == null) {
                    return false;
                }
                
                return true;
            } finally {
                Binder.restoreCallingIdentity(bid);
            }
        }

        private void close() {
            synchronized (mSessions) {
                if (mSessions.remove(toString()) == null) {
                    
                    return;
                }
            }
            if (mResponse != null) {
                
                mResponse.asBinder().unlinkToDeath(this, 0 );

                
                mResponse = null;
            }
            cancelTimeout();
            unbind();
        }

        @Override
        public void binderDied() {
            mResponse = null;
            close();
        }

        protected String toDebugString() {
            return toDebugString(SystemClock.elapsedRealtime());
        }

        protected String toDebugString(long now) {
            return "Session: expectLaunch " + mExpectActivityLaunch
                    + ", connected " + (mAuthenticator != null)
                    + ", stats (" + mNumResults + "/" + mNumRequestContinued
                    + "/" + mNumErrors + ")"
                    + ", lifetime " + ((now - mCreationTime) / 1000.0);
        }

        void bind() {
            try {
                boolean bound = AccountScopeAdmission.runWithSystemLease(mScope, () -> {
                            if (!isScopeCurrent()) {
                                return false;
                            }
                            if (Log.isLoggable(TAG, Log.VERBOSE)) {
                                Log.v(TAG, "initiating bind to authenticator type " + mAccountType);
                            }
                            return bindToAuthenticator(mAccountType);
                        });
                if (!bound) {
                    Log.d(TAG, "bind attempt failed for " + toDebugString());
                    onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION, "bind failure");
                }
            } catch (SecurityException rejected) {
                cancelForUserDeletion();
            } catch (Exception failure) {
                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                        "authenticator bind failed");
            }
        }

        private void unbind() {
            if (mAuthenticator != null) {
                mAuthenticator = null;
                mContext.unbindService(this);
            }
        }

        public void cancelTimeout() {
            mHandler.removeMessages(MESSAGE_TIMED_OUT, this);
        }

        @Override
        public final void onServiceConnected(ComponentName name, IBinder service) {
            try {
                AccountScopeAdmission.runWithSystemLease(mScope, () -> {
                            if (!isScopeCurrent()) {
                                throw new SecurityException(
                                        "AccountScope expired before authenticator connection");
                            }
                            mAuthenticator = IAccountAuthenticator.Stub.asInterface(service);
                            try {
                                run();
                            } catch (RemoteException e) {
                                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                                        "remote exception");
                            }
                            return null;
                        });
            } catch (SecurityException rejected) {
                cancelForUserDeletion();
            } catch (Exception failure) {
                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                        "authenticator connection callback failed");
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mAuthenticator = null;
            IAccountManagerResponse response = getResponseAndClose();
            if (response != null) {
                try {
                    response.onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                            "disconnected");
                } catch (RemoteException e) {
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, "Session.onServiceDisconnected: "
                                + "caught RemoteException while responding", e);
                    }
                }
            }
        }

        public abstract void run() throws RemoteException;

        public void onTimedOut() {
            IAccountManagerResponse response = getResponseAndClose();
            if (response != null) {
                try {
                    response.onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                            "timeout");
                } catch (RemoteException e) {
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, "Session.onTimedOut: caught RemoteException while responding",
                                e);
                    }
                }
            }
        }

        @Override
        public final void onResult(Bundle result) {
            if (mTerminal.get()) {
                return;
            }
            try {
                AccountScopeAdmission.runWithSystemLease(mScope, () -> {
                            if (!isScopeCurrent()) {
                                throw new SecurityException(
                                        "AccountScope expired before callback processing");
                            }
                            handleResultInScope(result);
                            return null;
                        });
            } catch (SecurityException rejected) {
                // A closed/retired profile is being deleted or has lost its
                // admission; cancellation closes this exact session once.
                cancelForUserDeletion();
            } catch (Exception failure) {
                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION,
                        "authenticator result callback failed");
            }
        }

        protected void handleResultInScope(Bundle result) {
            if (!isScopeCurrent()) {
                onError(AccountManager.ERROR_CODE_REMOTE_EXCEPTION, "AccountScope expired during callback");
                return;
            }
            mNumResults++;
            Intent intent = null;
            if (result != null) {
                boolean isSuccessfulConfirmCreds = result.getBoolean(
                        AccountManager.KEY_BOOLEAN_RESULT, false);
                boolean isSuccessfulUpdateCredsOrAddAccount =
                        result.containsKey(AccountManager.KEY_ACCOUNT_NAME)
                                && result.containsKey(AccountManager.KEY_ACCOUNT_TYPE);
                
                
                
                boolean needUpdate = mUpdateLastAuthenticatedTime
                        && (isSuccessfulConfirmCreds || isSuccessfulUpdateCredsOrAddAccount);
                if (needUpdate || mAuthDetailsRequired) {
                    boolean accountPresent = isAccountPresentInScope(
                            mScope, mAccountName, mAccountType);
                    if (needUpdate && accountPresent) {
                        updateLastAuthenticatedTime(mScope, mAccounts, new Account(mAccountName, mAccountType));
                    }
                    if (mAuthDetailsRequired) {
                        long lastAuthenticatedTime = -1;
                        if (accountPresent) {
                            lastAuthenticatedTime = mAccounts
                                    .findAccountLastAuthenticatedTime(
                                            new Account(mAccountName, mAccountType));
                        }
                        result.putLong(AccountManager.KEY_LAST_AUTHENTICATED_TIME,
                                lastAuthenticatedTime);
                    }
                }
            }
            if (result != null
                    && (intent = result.getParcelable(AccountManager.KEY_INTENT)) != null) {
                if (!checkKeyIntent(
                        Binder.getCallingUid(),
                        intent)) {
                    onError(AccountManager.ERROR_CODE_INVALID_RESPONSE,
                            "invalid intent in bundle returned");
                    return;
                }
            }
            if (result != null
                    && !TextUtils.isEmpty(result.getString(AccountManager.KEY_AUTHTOKEN))) {
                String accountName = result.getString(AccountManager.KEY_ACCOUNT_NAME);
                String accountType = result.getString(AccountManager.KEY_ACCOUNT_TYPE);
                if (!TextUtils.isEmpty(accountName) && !TextUtils.isEmpty(accountType)) {
                    Account account = new Account(accountName, accountType);


                }
            }
            IAccountManagerResponse response;
            if (mExpectActivityLaunch && result != null
                    && result.containsKey(AccountManager.KEY_INTENT)) {
                response = mResponse;
            } else {
                response = getResponseAndClose();
            }
            if (response != null) {
                try {
                    if (result == null) {
                        if (Log.isLoggable(TAG, Log.VERBOSE)) {
                            Log.v(TAG, getClass().getSimpleName()
                                    + " calling onError() on response " + response);
                        }
                        response.onError(AccountManager.ERROR_CODE_INVALID_RESPONSE,
                                "null bundle returned");
                    } else {
                        if (mStripAuthTokenFromResult) {
                            result.remove(AccountManager.KEY_AUTHTOKEN);
                        }
                        if (Log.isLoggable(TAG, Log.VERBOSE)) {
                            Log.v(TAG, getClass().getSimpleName()
                                    + " calling onResult() on response " + response);
                        }
                        if ((result.getInt(AccountManager.KEY_ERROR_CODE, -1) > 0) &&
                                (intent == null)) {
                            
                            response.onError(result.getInt(AccountManager.KEY_ERROR_CODE),
                                    result.getString(AccountManager.KEY_ERROR_MESSAGE));
                        } else {
                            response.onResult(result);
                        }
                    }
                } catch (RemoteException e) {
                    
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, "failure while notifying response", e);
                    }
                }
            }
        }

        @Override
        public void onRequestContinued() {
            mNumRequestContinued++;
        }

        @Override
        public void onError(int errorCode, String errorMessage) {
            mNumErrors++;
            IAccountManagerResponse response = getResponseAndClose();
            if (response != null) {
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, getClass().getSimpleName()
                            + " calling onError() on response " + response);
                }
                try {
                    response.onError(errorCode, errorMessage);
                } catch (RemoteException e) {
                    if (Log.isLoggable(TAG, Log.VERBOSE)) {
                        Log.v(TAG, "Session.onError: caught RemoteException while responding", e);
                    }
                }
            } else {
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, "Session.onError: already closed");
                }
            }
        }

        
        private boolean bindToAuthenticator(String authenticatorType) {
            if (!isScopeCurrent()) {
                return false;
            }
            AuthenticatorInfo authenticatorInfo = mAuthenticatorCache.authenticators.get(authenticatorType);
            if (authenticatorInfo == null) {
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, "there is no authenticator for " + authenticatorType
                            + ", bailing out");
                }
                return false;
            }








            Intent intent = new Intent();
            intent.setAction(AccountManager.ACTION_AUTHENTICATOR_INTENT);
            ComponentName componentName = new ComponentName(authenticatorInfo.serviceInfo.packageName, authenticatorInfo.serviceInfo.name);
            intent.setComponent(componentName);
            
            intent.putExtra("_B_|_UserId", mAccounts.userId);

            if (Log.isLoggable(TAG, Log.VERBOSE)) {
                Log.v(TAG, "performing bindService to " + componentName);
            }
            int flags = Context.BIND_AUTO_CREATE;



            if (!mContext.bindService(intent, this, flags)) {
                if (Log.isLoggable(TAG, Log.VERBOSE)) {
                    Log.v(TAG, "bindService to " + componentName + " failed");
                }
                return false;
            }

            return true;
        }
    }

    private void onResult(IAccountManagerResponse response, Bundle result) {
        if (result == null) {
            Log.e(TAG, "the result is unexpectedly null", new Exception());
        }
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, getClass().getSimpleName() + " calling onResult() on response "
                    + response);
        }
        try {
            response.onResult(result);
        } catch (RemoteException e) {
            
            
            if (Log.isLoggable(TAG, Log.VERBOSE)) {
                Log.v(TAG, "failure while notifying response", e);
            }
        }
    }


    private void validateTargetPackage(AccountScope scope, String targetPackage) {
        if (scope == null || TextUtils.isEmpty(targetPackage)) {
            throw new SecurityException("Target package is empty");
        }
        // These two package-name pseudo entries are part of AccountManager's
        // legacy visibility contract and do not denote installed packages.
        if (AccountManager.PACKAGE_NAME_KEY_LEGACY_VISIBLE.equals(targetPackage)
                || AccountManager.PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE.equals(targetPackage)) {
            return;
        }
        if (!AccountScopeResolver.isCurrent(scope)
                || !mPms.isInstalled(targetPackage, scope.key.virtualUserId)) {
            throw new SecurityException(
                    "Target package is not installed in the caller's active virtual profile");
        }
    }

    private void saveAuthTokenToDatabase(AccountScope scope, BUserAccounts accounts,
                                         Account account, String authTokenType,
                                         String authToken) {
        if (scope == null || accounts == null || account == null
                || TextUtils.isEmpty(authTokenType)) {
            throw new IllegalArgumentException("AccountScope, account and token type are required");
        }
        commitScopeMutation(scope, accounts, bucket -> {
            BAccount entry = bucket.getAccount(account);
            if (entry == null) {
                throw new IllegalArgumentException(
                        "Authenticator returned a token for an unknown scoped account");
            }
            entry.authTokens.put(authTokenType, authToken);
            return true;
        });
    }

    private boolean updateLastAuthenticatedTime(AccountScope scope,
                                                 BUserAccounts userAccounts, Account account) {
        if (scope == null || userAccounts == null || account == null) {
            return false;
        }
        return commitScopeMutation(scope, userAccounts, bucket -> {
            if (bucket.getAccount(account) == null) {
                return false;
            }
            bucket.updateLastAuthenticatedTime(account);
            return true;
        });
    }

    private String getCallingPackageName() {
        int callingPid = Binder.getCallingPid();
        ProcessRecord processByPid = BProcessManagerService.get().findProcessByPid(callingPid);
        if (processByPid == null)
            throw new IllegalArgumentException("ProcessRecord is null, PID: " + callingPid);
        return processByPid.getPackageName();
    }
}
