package top.niunaijun.blackbox.core.system.location;

import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.AtomicFile;
import android.util.SparseArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import black.android.location.BRILocationListener;
import black.android.location.BRILocationListenerStub;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.core.system.user.BUserManagerService;
import top.niunaijun.blackbox.entity.location.BCell;
import top.niunaijun.blackbox.entity.location.BLocation;
import top.niunaijun.blackbox.entity.location.BLocationConfig;
import top.niunaijun.blackbox.fake.frameworks.BLocationManager;
import top.niunaijun.blackbox.utils.Slog;

public class BLocationManagerService extends IBLocationManagerService.Stub implements ISystemService {
    public static final String TAG = "BLocationManagerService";
    private static final int MAX_CONFIG_BYTES = 32 * 1024 * 1024;
    private static final int MAX_CONFIG_USERS = 10000;
    private static final int LISTENER_SLEEP_MILLIS = 1000;

    private static final BLocationManagerService sService = new BLocationManagerService();

    private final Object mConfigLock = new Object();
    private final Object mConfigWriteLock = new Object();
    private final SparseArray<HashMap<String, BLocationConfig>> mLocationConfigs =
            new SparseArray<>();
    private BLocationConfig mGlobalConfig = new BLocationConfig();

    private final Object mListenerLock = new Object();
    private final Map<IBinder, LocationRecord> mLocationListeners = new HashMap<>();

    private final UserAccess mUserAccess;
    private final ConfigPersistence mPersistence;
    private final ExecutorService mThreadPool;
    private final CallbackPoster mCallbackPoster;
    private final LocationNotifier mLocationNotifier;

    public static BLocationManagerService get() {
        return sService;
    }

    public BLocationManagerService() {
        this(new UserAccess() {
            @Override
            public boolean isActive(int userId) {
                return BUserManagerService.get().exists(userId);
            }

            @Override
            public <T> T withActiveUser(int userId,
                                       BUserManagerService.ActiveUserOperation<T> operation)
                    throws Exception {
                return BUserManagerService.get().withActiveUser(userId, operation);
            }
        }, new AtomicConfigPersistence(), Executors.newCachedThreadPool(),
                new CallbackPoster() {
                    @Override
                    public void post(Runnable callback) {
                        BlackBoxCore.get().getHandler().post(callback);
                    }
                }, new LocationNotifier() {
                    @Override
                    public void notify(IBinder listener, BLocation location)
                            throws RemoteException {
                        if (BRILocationListenerStub.get() == null) {
                            throw new RemoteException("Location listener stub is unavailable");
                        }
                        IInterface listenerInterface =
                                BRILocationListenerStub.get().asInterface(listener);
                        if (listenerInterface == null) {
                            throw new RemoteException("Location listener interface is unavailable");
                        }
                        BRILocationListener.get(listenerInterface)
                                .onLocationChanged(location.convert2SystemLocation());
                    }
                });
    }

    BLocationManagerService(UserAccess userAccess, ConfigPersistence persistence,
                            ExecutorService threadPool, CallbackPoster callbackPoster,
                            LocationNotifier locationNotifier) {
        if (userAccess == null || persistence == null || threadPool == null
                || callbackPoster == null || locationNotifier == null) {
            throw new IllegalArgumentException("Location service dependencies are required");
        }
        mUserAccess = userAccess;
        mPersistence = persistence;
        mThreadPool = threadPool;
        mCallbackPoster = callbackPoster;
        mLocationNotifier = locationNotifier;
    }

    private <T> T withActiveUser(int userId,
                                 BUserManagerService.ActiveUserOperation<T> operation) {
        try {
            return mUserAccess.withActiveUser(userId, operation);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Location operation rejected because the virtual user is not ACTIVE", e);
        }
    }

    private BLocationConfig getOrCreateConfigLocked(int userId, String packageName) {
        if (userId < 0 || packageName == null || packageName.isEmpty()) {
            throw new IllegalArgumentException("A valid virtual user and package are required");
        }
        HashMap<String, BLocationConfig> packages = mLocationConfigs.get(userId);
        if (packages == null) {
            packages = new HashMap<>();
            mLocationConfigs.put(userId, packages);
        }
        BLocationConfig config = packages.get(packageName);
        if (config == null) {
            config = new BLocationConfig();
            config.pattern = BLocationManager.CLOSE_MODE;
            packages.put(packageName, config);
        }
        return config;
    }

    @Override
    public int getPattern(int userId, String packageName) {
        return withActiveUser(userId, () -> {
            synchronized (mConfigLock) {
                return getOrCreateConfigLocked(userId, packageName).pattern;
            }
        });
    }

    @Override
    public void setPattern(int userId, String packageName, int pattern) {
        mutateUserConfig(userId, packageName, config -> config.pattern = pattern);
    }

    @Override
    public void setCell(int userId, String packageName, BCell cell) {
        mutateUserConfig(userId, packageName, config -> config.cell = cell);
    }

    @Override
    public void setAllCell(int userId, String packageName, List<BCell> cells) {
        mutateUserConfig(userId, packageName, config -> config.allCell = cells);
    }

    @Override
    public void setNeighboringCell(int userId, String packageName, List<BCell> cells) {
        // Preserve the established storage mapping for this legacy endpoint.
        mutateUserConfig(userId, packageName, config -> config.allCell = cells);
    }

    @Override
    public List<BCell> getNeighboringCell(int userId, String packageName) {
        return withActiveUser(userId, () -> {
            synchronized (mConfigLock) {
                return getOrCreateConfigLocked(userId, packageName).allCell;
            }
        });
    }

    @Override
    public void setGlobalCell(BCell cell) {
        mutateGlobalConfig(state -> state.global.cell = cell);
    }

    @Override
    public void setGlobalAllCell(List<BCell> cells) {
        mutateGlobalConfig(state -> state.global.allCell = cells);
    }

    @Override
    public void setGlobalNeighboringCell(List<BCell> cells) {
        mutateGlobalConfig(state -> state.global.neighboringCellInfo = cells);
    }

    @Override
    public List<BCell> getGlobalNeighboringCell() {
        synchronized (mConfigLock) {
            return mGlobalConfig.neighboringCellInfo;
        }
    }

    @Override
    public BCell getCell(int userId, String packageName) {
        return withActiveUser(userId, () -> {
            synchronized (mConfigLock) {
                BLocationConfig config = getOrCreateConfigLocked(userId, packageName);
                switch (config.pattern) {
                    case BLocationManager.OWN_MODE:
                        return config.cell;
                    case BLocationManager.GLOBAL_MODE:
                        return mGlobalConfig.cell;
                    case BLocationManager.CLOSE_MODE:
                    default:
                        return null;
                }
            }
        });
    }

    @Override
    public List<BCell> getAllCell(int userId, String packageName) {
        return withActiveUser(userId, () -> {
            synchronized (mConfigLock) {
                BLocationConfig config = getOrCreateConfigLocked(userId, packageName);
                switch (config.pattern) {
                    case BLocationManager.OWN_MODE:
                        return config.allCell;
                    case BLocationManager.GLOBAL_MODE:
                        return mGlobalConfig.allCell;
                    case BLocationManager.CLOSE_MODE:
                    default:
                        return null;
                }
            }
        });
    }

    @Override
    public void setLocation(int userId, String packageName, BLocation location) {
        mutateUserConfig(userId, packageName, config -> config.location = location);
    }

    @Override
    public BLocation getLocation(int userId, String packageName) {
        return withActiveUser(userId, () -> {
            synchronized (mConfigLock) {
                BLocationConfig config = getOrCreateConfigLocked(userId, packageName);
                switch (config.pattern) {
                    case BLocationManager.OWN_MODE:
                        return config.location;
                    case BLocationManager.GLOBAL_MODE:
                        return mGlobalConfig.location;
                    case BLocationManager.CLOSE_MODE:
                    default:
                        return null;
                }
            }
        });
    }

    @Override
    public void setGlobalLocation(BLocation location) {
        mutateGlobalConfig(state -> state.global.location = location);
    }

    @Override
    public BLocation getGlobalLocation() {
        synchronized (mConfigLock) {
            return mGlobalConfig.location;
        }
    }

    private void mutateUserConfig(int userId, String packageName, UserConfigMutation mutation) {
        boolean saved = withActiveUser(userId, () -> commitConfigMutation(candidate -> {
            mutation.apply(getOrCreateConfig(candidate, userId, packageName));
        }));
        requirePersisted(saved, "user fake-location configuration");
    }

    private void mutateGlobalConfig(ConfigStateMutation mutation) {
        requirePersisted(commitConfigMutation(mutation), "global fake-location configuration");
    }

    private void requirePersisted(boolean saved, String description) {
        if (!saved) {
            throw new IllegalStateException("Could not atomically persist " + description);
        }
    }

    /**
     * Mutations are prepared on a detached candidate. Readers continue seeing
     * the previous published state until AtomicFile reports a successful commit.
     * Writers serialize through mConfigWriteLock, but no config monitor is held
     * across disk I/O.
     */
    private boolean commitConfigMutation(ConfigStateMutation mutation) {
        synchronized (mConfigWriteLock) {
            ConfigState candidate;
            byte[] encoded;
            try {
                synchronized (mConfigLock) {
                    candidate = snapshotConfigLocked();
                }
                mutation.apply(candidate);
                encoded = encodeConfig(candidate);
            } catch (RuntimeException failure) {
                Slog.e(TAG, "Fake-location candidate mutation/encoding failed", failure);
                return false;
            }

            boolean saved;
            try {
                saved = mPersistence.write(encoded);
            } catch (RuntimeException failure) {
                Slog.e(TAG, "Fake-location config persistence threw", failure);
                saved = false;
            }
            if (!saved) {
                return false;
            }

            synchronized (mConfigLock) {
                restoreConfigLocked(candidate);
            }
            return true;
        }
    }

    private BLocationConfig getOrCreateConfig(ConfigState state, int userId,
                                               String packageName) {
        if (state == null || userId < 0 || packageName == null || packageName.isEmpty()) {
            throw new IllegalArgumentException("A valid virtual user and package are required");
        }
        HashMap<String, BLocationConfig> packages = state.users.get(userId);
        if (packages == null) {
            packages = new HashMap<>();
            state.users.put(userId, packages);
        }
        BLocationConfig config = packages.get(packageName);
        if (config == null) {
            config = new BLocationConfig();
            config.pattern = BLocationManager.CLOSE_MODE;
            packages.put(packageName, config);
        }
        return config;
    }

    private ConfigState snapshotConfigLocked() {
        ConfigState snapshot = new ConfigState();
        snapshot.global = copyConfig(mGlobalConfig);
        for (int i = 0; i < mLocationConfigs.size(); i++) {
            int userId = mLocationConfigs.keyAt(i);
            HashMap<String, BLocationConfig> source = mLocationConfigs.valueAt(i);
            HashMap<String, BLocationConfig> copy = new HashMap<>();
            for (Map.Entry<String, BLocationConfig> entry : source.entrySet()) {
                copy.put(entry.getKey(), copyConfig(entry.getValue()));
            }
            snapshot.users.put(userId, copy);
        }
        return snapshot;
    }

    private void restoreConfigLocked(ConfigState snapshot) {
        mGlobalConfig = copyConfig(snapshot.global);
        mLocationConfigs.clear();
        for (int i = 0; i < snapshot.users.size(); i++) {
            int userId = snapshot.users.keyAt(i);
            HashMap<String, BLocationConfig> source = snapshot.users.valueAt(i);
            HashMap<String, BLocationConfig> copy = new HashMap<>();
            for (Map.Entry<String, BLocationConfig> entry : source.entrySet()) {
                copy.put(entry.getKey(), copyConfig(entry.getValue()));
            }
            mLocationConfigs.put(userId, copy);
        }
    }

    private static BLocationConfig copyConfig(BLocationConfig source) {
        if (source == null) {
            return new BLocationConfig();
        }
        Parcel parcel = Parcel.obtain();
        try {
            source.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            return BLocationConfig.CREATOR.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
    }

    private static byte[] encodeConfig(ConfigState state) {
        Parcel parcel = Parcel.obtain();
        try {
            state.global.writeToParcel(parcel, 0);
            parcel.writeInt(state.users.size());
            for (int i = 0; i < state.users.size(); i++) {
                int userId = state.users.keyAt(i);
                parcel.writeInt(userId);
                parcel.writeMap(state.users.valueAt(i));
            }
            byte[] bytes = parcel.marshall();
            if (bytes.length > MAX_CONFIG_BYTES) {
                throw new IllegalStateException("Fake-location config exceeds its size limit");
            }
            return bytes;
        } finally {
            parcel.recycle();
        }
    }

    private ConfigState decodeConfig(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_CONFIG_BYTES) {
            throw new IOException("Invalid fake-location config size");
        }
        Parcel parcel = Parcel.obtain();
        try {
            parcel.unmarshall(bytes, 0, bytes.length);
            parcel.setDataPosition(0);
            ConfigState decoded = new ConfigState();
            decoded.global = BLocationConfig.CREATOR.createFromParcel(parcel);
            int userCount = parcel.readInt();
            if (userCount < 0 || userCount > MAX_CONFIG_USERS) {
                throw new IOException("Invalid fake-location user count");
            }
            for (int i = 0; i < userCount; i++) {
                int userId = parcel.readInt();
                if (userId < 0 || decoded.users.indexOfKey(userId) >= 0) {
                    throw new IOException("Invalid or duplicate fake-location user ID");
                }
                HashMap<?, ?> raw = (HashMap<?, ?>) parcel.readHashMap(
                        BLocationConfig.class.getClassLoader());
                if (raw == null) {
                    throw new IOException("Null fake-location package map");
                }
                HashMap<String, BLocationConfig> packages = new HashMap<>();
                for (Map.Entry<?, ?> entry : raw.entrySet()) {
                    if (!(entry.getKey() instanceof String)
                            || !(entry.getValue() instanceof BLocationConfig)) {
                        throw new IOException("Invalid fake-location package record");
                    }
                    packages.put((String) entry.getKey(),
                            (BLocationConfig) entry.getValue());
                }
                decoded.users.put(userId, packages);
            }
            if (parcel.dataAvail() != 0) {
                throw new IOException("Trailing fake-location config bytes");
            }
            return decoded;
        } catch (RuntimeException failure) {
            throw new IOException("Could not decode fake-location config", failure);
        } finally {
            parcel.recycle();
        }
    }

    private void loadConfig() {
        try {
            byte[] bytes = mPersistence.read();
            if (bytes == null) {
                return;
            }
            ConfigState decoded = decodeConfig(bytes);
            synchronized (mConfigWriteLock) {
                synchronized (mConfigLock) {
                    restoreConfigLocked(decoded);
                }
            }
        } catch (Exception e) {
            // Preserve a corrupt file for diagnosis/recovery. Never silently
            // erase global or sibling-user settings during startup.
            Slog.e(TAG, "Could not load fake-location config; keeping defaults", e);
        }
    }

    private BLocation getLocationForWorker(int userId, String packageName) {
        if (!mUserAccess.isActive(userId)) {
            return null;
        }
        synchronized (mConfigLock) {
            HashMap<String, BLocationConfig> packages = mLocationConfigs.get(userId);
            if (packages == null) {
                return null;
            }
            BLocationConfig config = packages.get(packageName);
            if (config == null) {
                return null;
            }
            switch (config.pattern) {
                case BLocationManager.OWN_MODE:
                    return config.location;
                case BLocationManager.GLOBAL_MODE:
                    return mGlobalConfig.location;
                case BLocationManager.CLOSE_MODE:
                default:
                    return null;
            }
        }
    }

    @Override
    public void requestLocationUpdates(IBinder listener, String packageName, int userId)
            throws RemoteException {
        if (listener == null || packageName == null || packageName.isEmpty()
                || !listener.pingBinder()) {
            return;
        }
        try {
            mUserAccess.withActiveUser(userId, () -> {
                synchronized (mListenerLock) {
                    LocationRecord existing = mLocationListeners.get(listener);
                    if (existing != null && !existing.isCancelled()) {
                        return null;
                    }
                    if (existing != null) {
                        mLocationListeners.remove(listener);
                        cancelRecord(listener, existing);
                    }

                    LocationRecord record = new LocationRecord(listener, packageName, userId);
                    record.deathRecipient = () -> onBinderDied(listener, record);
                    mLocationListeners.put(listener, record);
                    try {
                        listener.linkToDeath(record.deathRecipient, 0);
                    } catch (RemoteException deadBinder) {
                        mLocationListeners.remove(listener);
                        record.cancelWorker();
                        throw deadBinder;
                    }
                    if (record.isCancelled()) {
                        return null;
                    }
                    FutureTask<Void> task = record.createWorkerTask(() -> {
                        runLocationWorker(listener, record);
                        return null;
                    });
                    try {
                        mThreadPool.execute(task);
                    } catch (RuntimeException rejected) {
                        mLocationListeners.remove(listener);
                        cancelRecord(listener, record);
                        throw rejected;
                    }
                }
                return null;
            });
        } catch (RemoteException e) {
            throw e;
        } catch (Exception e) {
            RemoteException remote = new RemoteException(
                    "Location listener registration rejected for inactive virtual user");
            remote.initCause(e);
            throw remote;
        }
    }

    @Override
    public void removeUpdates(IBinder listener) {
        if (listener == null) {
            return;
        }
        LocationRecord record;
        synchronized (mListenerLock) {
            record = mLocationListeners.remove(listener);
        }
        if (record != null) {
            cancelRecord(listener, record);
        }
    }

    private void runLocationWorker(IBinder listener, LocationRecord record) {
        BLocation lastLocation = null;
        long lastSentAt = 0L;
        try {
            while (shouldRun(listener, record)) {
                record.incrementLoopIterations();
                BLocation location = getLocationForWorker(
                        record.userId, record.packageName);
                if (location == null) {
                    if (!sleepUnlessCancelled(record)) {
                        break;
                    }
                    continue;
                }

                long now = System.currentTimeMillis();
                boolean sameLocation = lastLocation != null
                        && lastLocation.getLatitude() == location.getLatitude()
                        && lastLocation.getLongitude() == location.getLongitude();
                if (sameLocation && (now - lastSentAt) < 3000L) {
                    if (!sleepUnlessCancelled(record)) {
                        break;
                    }
                    continue;
                }

                lastLocation = location;
                lastSentAt = now;
                mCallbackPoster.post(() ->
                        deliverLocationCallback(listener, record, location));

                if (!sleepUnlessCancelled(record)) {
                    break;
                }
            }
        } catch (RuntimeException failure) {
            Slog.e(TAG, "Location listener worker failed", failure);
        } finally {
            removeListenerIfSame(listener, record);
        }
    }

    private boolean shouldRun(IBinder listener, LocationRecord record) {
        if (record.isCancelled() || !listener.pingBinder()
                || !isCurrentListener(listener, record)) {
            return false;
        }
        try {
            return mUserAccess.isActive(record.userId);
        } catch (RuntimeException failure) {
            return false;
        }
    }

    /**
     * A per-user in-flight lease is held across notification, but its monitor
     * is not. Synchronous callbacks may safely re-enter Location APIs. Deletion
     * closes admission and drains leases before the DELETING journal is written.
     */
    private void deliverLocationCallback(IBinder listener, LocationRecord record,
                                         BLocation location) {
        try {
            mUserAccess.withActiveUser(record.userId, () -> {
                if (record.isCancelled() || !listener.pingBinder()
                        || !isCurrentListener(listener, record)) {
                    return null;
                }
                mLocationNotifier.notify(listener, location);
                return null;
            });
        } catch (RemoteException deadBinder) {
            onBinderDied(listener, record);
        } catch (Exception inactiveOrStale) {
            // Inactive, cancelled or replaced records are rejected fail-closed.
        }
    }

    private boolean isCurrentListener(IBinder listener, LocationRecord expected) {
        synchronized (mListenerLock) {
            return mLocationListeners.get(listener) == expected;
        }
    }

    private boolean sleepUnlessCancelled(LocationRecord record) {
        try {
            Thread.sleep(LISTENER_SLEEP_MILLIS);
            return !record.isCancelled();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void onBinderDied(IBinder listener, LocationRecord record) {
        synchronized (mListenerLock) {
            if (mLocationListeners.get(listener) == record) {
                mLocationListeners.remove(listener);
            }
        }
        cancelRecord(listener, record);
    }

    private void removeListenerIfSame(IBinder listener, LocationRecord record) {
        synchronized (mListenerLock) {
            if (mLocationListeners.get(listener) == record) {
                mLocationListeners.remove(listener);
            }
        }
        record.markCancelled();
        unlinkDeathRecipient(listener, record);
    }

    private void cancelRecord(IBinder listener, LocationRecord record) {
        record.cancelWorker();
        unlinkDeathRecipient(listener, record);
    }

    private void unlinkDeathRecipient(IBinder listener, LocationRecord record) {
        if (listener != null && record.deathRecipient != null) {
            try {
                listener.unlinkToDeath(record.deathRecipient, 0);
            } catch (RuntimeException ignored) {
                // A binder may already have delivered its death notification.
            }
        }
    }

    /**
     * Exact-user C2.3 hook. It cancels only listeners owned by userId, waits
     * for their worker tasks to exit, atomically removes only that user's
     * configuration bucket, then independently reads the persisted file back.
     */
    public boolean removeUserForDeletion(int userId, long timeoutMillis) {
        if (userId < 0 || timeoutMillis < 0L) {
            return false;
        }

        List<Map.Entry<IBinder, LocationRecord>> removed = new ArrayList<>();
        synchronized (mListenerLock) {
            Iterator<Map.Entry<IBinder, LocationRecord>> iterator =
                    mLocationListeners.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<IBinder, LocationRecord> entry = iterator.next();
                if (entry.getValue().userId == userId) {
                    removed.add(new java.util.AbstractMap.SimpleImmutableEntry<>(
                            entry.getKey(), entry.getValue()));
                    iterator.remove();
                }
            }
        }

        for (Map.Entry<IBinder, LocationRecord> entry : removed) {
            cancelRecord(entry.getKey(), entry.getValue());
        }

        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        for (Map.Entry<IBinder, LocationRecord> entry : removed) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0L
                    || !entry.getValue().awaitFinished(remaining, TimeUnit.NANOSECONDS)) {
                return false;
            }
        }

        boolean persisted = commitConfigMutation(candidate -> candidate.users.remove(userId));
        if (!persisted) {
            return false;
        }
        try {
            return isPersistedUserBucketAbsent(userId);
        } catch (IOException e) {
            Slog.e(TAG, "Could not verify fake-location removal for user " + userId, e);
            return false;
        }
    }

    private boolean isPersistedUserBucketAbsent(int userId) throws IOException {
        byte[] bytes = mPersistence.read();
        if (bytes == null) {
            return true;
        }
        ConfigState readback = decodeConfig(bytes);
        return readback.users.get(userId) == null;
    }

    @Override
    public void systemReady() {
        loadConfig();
    }

    interface UserAccess {
        boolean isActive(int userId);
        <T> T withActiveUser(int userId,
                             BUserManagerService.ActiveUserOperation<T> operation)
                throws Exception;
    }

    interface ConfigPersistence {
        byte[] read() throws IOException;
        boolean write(byte[] bytes);
    }

    interface CallbackPoster {
        void post(Runnable callback);
    }

    interface LocationNotifier {
        void notify(IBinder listener, BLocation location) throws RemoteException;
    }

    private interface UserConfigMutation {
        void apply(BLocationConfig config);
    }

    private interface ConfigStateMutation {
        void apply(ConfigState candidate);
    }

    private static final class ConfigState {
        BLocationConfig global = new BLocationConfig();
        final SparseArray<HashMap<String, BLocationConfig>> users = new SparseArray<>();
    }

    private static final class AtomicConfigPersistence implements ConfigPersistence {
        @Override
        public byte[] read() throws IOException {
            File file = BEnvironment.getFakeLocationConf();
            File backup = new File(file.getPath() + ".bak");
            if (!file.exists() && !backup.exists()) {
                return null;
            }
            AtomicFile atomicFile = new AtomicFile(file);
            try (FileInputStream input = atomicFile.openRead();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > MAX_CONFIG_BYTES) {
                        throw new IOException("Fake-location config exceeds its size limit");
                    }
                    output.write(buffer, 0, count);
                }
                return output.toByteArray();
            }
        }

        @Override
        public boolean write(byte[] bytes) {
            if (bytes == null || bytes.length > MAX_CONFIG_BYTES) {
                return false;
            }
            File file = BEnvironment.getFakeLocationConf();
            File parent = file.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.exists()
                    && !parent.mkdirs() && !parent.isDirectory()) {
                return false;
            }

            AtomicFile atomicFile = new AtomicFile(file);
            FileOutputStream output = null;
            try {
                output = atomicFile.startWrite();
                output.write(bytes);
                output.flush();
                atomicFile.finishWrite(output);
                output = null;
                return true;
            } catch (Throwable failure) {
                if (output != null) {
                    atomicFile.failWrite(output);
                }
                Slog.e(TAG, "Atomic fake-location config write failed", failure);
                return false;
            }
        }
    }

    void shutdownForTest() {
        mThreadPool.shutdownNow();
    }

    LocationRecord getListenerRecordForTest(IBinder listener) {
        synchronized (mListenerLock) {
            return mLocationListeners.get(listener);
        }
    }

    int listenerCountForTest() {
        synchronized (mListenerLock) {
            return mLocationListeners.size();
        }
    }

    boolean hasUserConfigForTest(int userId) {
        synchronized (mConfigLock) {
            return mLocationConfigs.get(userId) != null;
        }
    }

    boolean hasPersistedUserConfigForTest(int userId) throws IOException {
        byte[] bytes = mPersistence.read();
        return bytes != null && decodeConfig(bytes).users.get(userId) != null;
    }

}
