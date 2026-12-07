package top.niunaijun.blackbox.core.system.user;

import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import androidx.core.util.AtomicFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.core.system.location.BLocationManagerService;
import top.niunaijun.blackbox.core.system.accounts.BAccountManagerService;
import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.utils.CloseUtils;
import top.niunaijun.blackbox.utils.FileUtils;

public class BUserManagerService extends IBUserManagerService.Stub implements ISystemService {
    private static final String TAG = "BUserManagerService";
    private static BUserManagerService sService = new BUserManagerService();

    public final HashMap<Integer, BUserInfo> mUsers = new HashMap<>();
    public final Object mUserLock = new Object();

    // Serializes user.conf snapshots and registry state transitions. It is
    // never acquired while holding mUserLock or mUsers.
    private final Object mUserOperationLock = new Object();
    // Each profile has an independent in-flight admission gate. No gate
    // monitor is held across Binder, disk I/O or subsystem callbacks.
    private final HashMap<Integer, UserAdmissionGate> mUserAdmissionGates =
            new HashMap<>();
    private volatile UserRegistryStore mRegistry;
    private volatile boolean mRegistryReady;
    private volatile BUserDeletionCoordinator mDeletionCoordinator;

    public static BUserManagerService get() {
        return sService;
    }

    @Override
    public void systemReady() {
        mRegistryReady = false;
        mRegistry = null;
        mDeletionCoordinator = null;
        if (!scanUserL()) {
            Log.e(TAG, "Registry migration stopped: legacy user.conf is unreadable");
            return;
        }
        try {
            Set<Integer> legacyIds = new HashSet<>();
            synchronized (mUserLock) {
                synchronized (mUsers) {
                    legacyIds.addAll(mUsers.keySet());
                }
            }
            Set<Integer> directoryIds = discoverDirectoryUserIds();
            UserRegistryStore registry =
                    new UserRegistryStore(BEnvironment.getUserRegistryConf());
            registry.loadOrMigrate(legacyIds, directoryIds);
            mRegistry = registry;
            mDeletionCoordinator = createDeletionCoordinator(registry);
            mRegistryReady = true;
            Log.i(TAG, "Virtual-user registry loaded; highWater="
                    + registry.getHighWaterUserId());
            Log.w(TAG,
                    "One-time legacy limitation: IDs deleted before migration with every record and directory trace removed cannot be reconstructed.");
        } catch (Exception e) {
            mRegistry = null;
            mRegistryReady = false;
            Log.e(TAG, "Virtual-user registry migration failed closed", e);
        }
    }

    @Override
    public BUserInfo getUserInfo(int userId) {
        if (userId < 0 || !isRegistryActive(userId)) {
            return null;
        }
        synchronized (mUserLock) {
            synchronized (mUsers) {
                return mUsers.get(userId);
            }
        }
    }

    @Override
    public boolean exists(int userId) {
        if (userId < 0 || !isRegistryActive(userId)) {
            return false;
        }
        synchronized (mUserLock) {
            synchronized (mUsers) {
                return mUsers.containsKey(userId);
            }
        }
    }

    /**
     * Strict compatibility entry point: only a never-before-admitted ID above
     * the persisted high-water mark can be claimed. Existing ACTIVE users are
     * returned idempotently; PROVISIONING, retired and unknown lower IDs fail.
     */
    @Override
    public BUserInfo createUser(int userId) throws RemoteException {
        if (userId < 0 || !isRegistryReady()) {
            return null;
        }
        synchronized (mUserOperationLock) {
            BUserInfo existing = getUserInfo(userId);
            if (existing != null) {
                return existing;
            }
            try {
                int admission = mRegistry.reserveExplicitUserId(userId);
                if (admission == UserRegistryStore.ADMISSION_ALREADY_ACTIVE) {
                    // Registry and user.conf disagree. Do not silently recreate
                    // or rewrite an ACTIVE identity whose record is missing.
                    return null;
                }
                if (admission != UserRegistryStore.ADMISSION_RESERVED) {
                    return null;
                }
                return persistAndActivateReservedUser(userId);
            } catch (IOException e) {
                Log.e(TAG, "Explicit virtual-user admission failed for " + userId, e);
                return null;
            }
        }
    }

    /**
     * Canonical allocator entry point. The ID is durably reserved before it is
     * returned and user.conf must commit before lifecycle becomes ACTIVE.
     */
    @Override
    public BUserInfo createUserWithNextId() throws RemoteException {
        if (!isRegistryReady()) {
            return null;
        }
        synchronized (mUserOperationLock) {
            try {
                int userId = mRegistry.reserveNextUserId();
                return persistAndActivateReservedUser(userId);
            } catch (IOException e) {
                Log.e(TAG, "Monotonic virtual-user allocation failed", e);
                return null;
            }
        }
    }

    private BUserInfo persistAndActivateReservedUser(int userId) {
        BUserInfo created = new BUserInfo();
        created.id = userId;
        created.status = BUserStatus.ENABLE;
        created.createTime = System.currentTimeMillis();

        ArrayList<BUserInfo> snapshot = snapshotUsers();
        for (BUserInfo current : snapshot) {
            if (current.id == userId) {
                // A stale map row must not be overwritten by a new reservation.
                return null;
            }
        }
        snapshot.add(created);

        // No user-map monitor is held across AtomicFile I/O. If the write fails,
        // the durable PROVISIONING reservation remains burned and is never
        // returned to the caller as a usable profile.
        if (!saveUserInfoSnapshot(snapshot)) {
            return null;
        }

        try {
            if (!mRegistry.markUserActive(userId)) {
                Log.e(TAG, "Registry refused PROVISIONING -> ACTIVE for " + userId);
                return null;
            }
        } catch (IOException e) {
            // user.conf is durable but the registry remains PROVISIONING; on
            // restart loadOrMigrate reconciles this exact matching user.conf ID.
            Log.e(TAG, "Could not commit ACTIVE lifecycle state for " + userId, e);
            return null;
        }

        synchronized (mUserLock) {
            synchronized (mUsers) {
                if (mUsers.containsKey(userId)) {
                    // An unexpected concurrent writer is an integrity failure.
                    Log.e(TAG, "User map changed during serialized creation for " + userId);
                    return null;
                }
                mUsers.put(userId, created);
            }
        }
        openUserAdmission(userId);
        return created;
    }

    @Override
    public List<BUserInfo> getUsers() {
        if (!isRegistryReady()) {
            return new ArrayList<>();
        }
        try {
            Set<Integer> activeIds = new HashSet<>(mRegistry.getActiveUserIds());
            ArrayList<BUserInfo> result = new ArrayList<>();
            for (BUserInfo info : snapshotUsers()) {
                if (activeIds.contains(info.id)) {
                    result.add(info);
                }
            }
            return result;
        } catch (IOException e) {
            Log.e(TAG, "Could not enumerate ACTIVE virtual users; failing closed", e);
            return new ArrayList<>();
        }
    }

    public List<BUserInfo> getAllUsers() {
        return getUsers();
    }

    @Override
    public BUserDeletionResult deleteUserWithResult(int userId) throws RemoteException {
        if (userId < 0) {
            throw new IllegalArgumentException("virtual user ID must be non-negative");
        }
        BUserDeletionCoordinator coordinator = mDeletionCoordinator;
        if (!isRegistryReady() || coordinator == null) {
            throw new RemoteException("Deletion coordinator is not ready");
        }
        synchronized (mUserOperationLock) {
            UserAdmissionGate gate = getUserAdmissionGate(userId);
            final boolean drained;
            try {
                drained = gate.closeAndDrain(5000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                if (isRegistryActive(userId)) {
                    gate.reopen();
                }
                RemoteException remote = new RemoteException(
                        "Interrupted while draining active virtual-user operations");
                remote.initCause(interrupted);
                throw remote;
            }
            if (!drained) {
                if (isRegistryActive(userId)) {
                    gate.reopen();
                }
                throw new RemoteException(
                        "Timed out draining active virtual-user operations; deletion was not started");
            }
            try {
                return coordinator.deleteUser(userId);
            } catch (IOException e) {
                // A failed journal write may have rolled back before ACTIVE ->
                // DELETING became durable. Reopen only after an independent
                // read-from-storage proves that this exact user is still ACTIVE.
                if (!reopenAdmissionIfDurablyActive(gate, mRegistry, userId)) {
                    Log.w(TAG, "Keeping virtual-user admission closed after deletion failure: "
                            + userId);
                }
                Log.e(TAG, "Virtual-user deletion journal/coordinator failed", e);
                RemoteException remote = new RemoteException(
                        "Virtual-user deletion outcome is not safely committed");
                remote.initCause(e);
                throw remote;
            }
        }
    }

    /**
     * Source-compatible legacy endpoint. It never treats a partial/retryable
     * result as success; callers that need progress must use deleteUserWithResult.
     */
    @Override
    public void deleteUser(int userId) throws RemoteException {
        BUserDeletionResult result = deleteUserWithResult(userId);
        if (result.statusCode != BUserDeletionResult.STATUS_SUCCESS
                && result.statusCode != BUserDeletionResult.STATUS_ALREADY_DELETED) {
            throw new RemoteException("Virtual-user deletion is incomplete: "
                    + result.statusCode + " / " + result.errorCode);
        }
    }

    private BUserDeletionCoordinator createDeletionCoordinator(UserRegistryStore registry) {
        return new BUserDeletionCoordinator(new BUserDeletionCoordinator.Journal() {
            @Override
            public UserRegistryStore.DeletionOperation beginDeletion(int userId)
                    throws IOException {
                return registry.beginDeletion(userId);
            }

            @Override
            public boolean updateProgress(int userId, long operationId, int completedStage)
                    throws IOException {
                return registry.updateDeletionProgress(userId, operationId, completedStage);
            }

            @Override
            public boolean markRetryable(int userId, long operationId, int completedStage,
                                         String errorCode, List<String> failedComponents)
                    throws IOException {
                return registry.markDeletionRetryable(userId, operationId, completedStage,
                        errorCode, failedComponents);
            }

            @Override
            public boolean markDeleted(int userId, long operationId) throws IOException {
                return registry.markDeletedAfterVerification(userId, operationId);
            }
        }, new BUserDeletionCoordinator.StageExecutor() {
            @Override
            public String executeStage(int userId, long operationId, int stage) {
                if (stage == BUserDeletionResult.STAGE_PROCESSES_STOPPED) {
                    return BProcessManagerService.get().killUserProcessesAndWait(userId, 5000L)
                            ? null : "PROCESS_STOP_NOT_VERIFIED";
                }
                if (stage == BUserDeletionResult.STAGE_SUBSYSTEMS_PURGED) {
                    if (!BLocationManagerService.get().removeUserForDeletion(userId, 5000L)) {
                        return "LOCATION_PURGE_NOT_VERIFIED";
                    }
                    if (!BAccountManagerService.get().removeUserForDeletion(userId, 5000L)) {
                        return "ACCOUNT_MANAGER_PURGE_NOT_VERIFIED";
                    }
                    // Notifications and remaining host/runtime hooks are not
                    // yet complete. Keep the durable operation retryable.
                    return "NOTIFICATION_HOOK_PENDING";
                }
                // Activity/ActiveServices, Jobs, AccountManager, notifications,
                // host metadata and shortcut hooks are still required.
                return "STAGE_HOOK_NOT_IMPLEMENTED";
            }

            @Override
            public boolean verifyDeletion(int userId, long operationId) {
                // A missing Stage 9.44 subsystem hook must always block success.
                return false;
            }
        });
    }

    public interface ActiveUserOperation<T> {
        T run() throws Exception;
    }

    /**
     * Admits one operation against an ACTIVE profile. The per-user gate protects
     * only the admission counter; the operation itself runs without holding a
     * monitor, so synchronous Binder callbacks may safely re-enter this API.
     */
    public <T> T withActiveUser(int userId, ActiveUserOperation<T> operation)
            throws Exception {
        if (operation == null) {
            throw new IllegalArgumentException("active-user operation is null");
        }
        if (!isRegistryReady() || !isRegistryActive(userId)) {
            throw new SecurityException("Virtual user is not ACTIVE: " + userId);
        }
        UserAdmissionGate gate = getUserAdmissionGate(userId);
        gate.enter();
        try {
            return operation.run();
        } finally {
            gate.leave();
        }
    }

    private UserAdmissionGate getUserAdmissionGate(int userId) {
        synchronized (mUserAdmissionGates) {
            UserAdmissionGate gate = mUserAdmissionGates.get(userId);
            if (gate == null) {
                gate = new UserAdmissionGate();
                mUserAdmissionGates.put(userId, gate);
            }
            return gate;
        }
    }

    private void openUserAdmission(int userId) {
        getUserAdmissionGate(userId).reopen();
    }

    /**
     * Admission recovery is allowed only after a fresh durable registry read
     * proves that the target lifecycle transition did not commit.
     *
     * @return true only when the exact target gate was reopened.
     */
    static boolean reopenAdmissionIfDurablyActive(UserAdmissionGate gate,
                                                   UserRegistryStore registry,
                                                   int userId) {
        if (gate == null || registry == null || userId < 0) {
            return false;
        }
        try {
            if (registry.isUserActiveFromStorage(userId)) {
                gate.reopen();
                return true;
            }
        } catch (IOException ignored) {
            // Unknown/corrupt/unreadable durable state must remain fail-closed.
        }
        return false;
    }

    static final class UserAdmissionGate {
        private boolean accepting = true;
        private int inFlight;
        // A pre-admitted operation may make synchronous nested calls on the
        // same thread after closure. New threads remain rejected.
        private final HashMap<Thread, Integer> inFlightByThread = new HashMap<>();

        synchronized void enter() {
            Thread current = Thread.currentThread();
            Integer owned = inFlightByThread.get(current);
            if (!accepting && (owned == null || owned == 0)) {
                throw new SecurityException("Virtual user admission is closed");
            }
            inFlight++;
            inFlightByThread.put(current, owned == null ? 1 : owned + 1);
        }

        synchronized void leave() {
            Thread current = Thread.currentThread();
            Integer owned = inFlightByThread.get(current);
            if (owned == null || owned <= 0) {
                throw new IllegalStateException(
                        "Virtual user admission lease released by a non-owner thread");
            }
            if (inFlight <= 0) {
                throw new IllegalStateException(
                        "Virtual user admission global in-flight counter underflow");
            }
            if (owned == 1) {
                inFlightByThread.remove(current);
            } else {
                inFlightByThread.put(current, owned - 1);
            }
            inFlight--;
            if (inFlight == 0) {
                notifyAll();
            }
        }

        boolean closeAndDrain(long timeoutMillis) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            synchronized (this) {
                accepting = false;
                while (inFlight > 0) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L) {
                        return false;
                    }
                    long millis = TimeUnit.NANOSECONDS.toMillis(remaining);
                    int nanos = (int) (remaining - TimeUnit.MILLISECONDS.toNanos(millis));
                    wait(millis, nanos);
                }
                return true;
            }
        }

        synchronized void reopen() {
            accepting = true;
        }
    }

    private boolean isRegistryReady() {
        return mRegistryReady && mRegistry != null;
    }

    private boolean isRegistryActive(int userId) {
        UserRegistryStore registry = mRegistry;
        if (userId < 0 || !mRegistryReady || registry == null) {
            return false;
        }
        try {
            return registry.isUserActive(userId);
        } catch (IOException e) {
            Log.e(TAG, "Lifecycle lookup failed closed for user " + userId, e);
            return false;
        }
    }

    public boolean isDeletionInProgress(int userId) {
        UserRegistryStore registry = mRegistry;
        if (userId < 0 || !mRegistryReady || registry == null) {
            return false;
        }
        try {
            return registry.isUserDeletionInProgress(userId);
        } catch (IOException e) {
            Log.e(TAG, "Deletion lifecycle lookup failed closed for user " + userId, e);
            return false;
        }
    }

    private ArrayList<BUserInfo> snapshotUsers() {
        synchronized (mUserLock) {
            synchronized (mUsers) {
                return new ArrayList<>(mUsers.values());
            }
        }
    }

    private boolean saveUserInfoSnapshot(List<BUserInfo> snapshot) {
        Parcel parcel = Parcel.obtain();
        AtomicFile atomicFile = new AtomicFile(BEnvironment.getUserInfoConf());
        FileOutputStream output = null;
        try {
            parcel.writeTypedList(snapshot);
            output = atomicFile.startWrite();
            FileUtils.writeParcelToOutput(parcel, output);
            atomicFile.finishWrite(output);
            output = null;
            return true;
        } catch (IOException e) {
            if (output != null) {
                atomicFile.failWrite(output);
            }
            Log.e(TAG, "Could not persist virtual-user snapshot", e);
            return false;
        } finally {
            parcel.recycle();
            CloseUtils.close(output);
        }
    }

    private void saveUserInfoLocked() {
        Parcel parcel = Parcel.obtain();
        AtomicFile atomicFile = new AtomicFile(BEnvironment.getUserInfoConf());
        FileOutputStream fileOutputStream = null;
        try {
            ArrayList<BUserInfo> bUsers = new ArrayList<>(mUsers.values());
            parcel.writeTypedList(bUsers);
            try {
                fileOutputStream = atomicFile.startWrite();
                FileUtils.writeParcelToOutput(parcel, fileOutputStream);
                atomicFile.finishWrite(fileOutputStream);
            } catch (IOException e) {
                Log.e(TAG, "Legacy user.conf update failed", e);
                atomicFile.failWrite(fileOutputStream);
            } finally {
                CloseUtils.close(fileOutputStream);
            }
        } finally {
            parcel.recycle();
        }
    }

    private boolean scanUserL() {
        Parcel parcel = Parcel.obtain();
        InputStream input = null;
        try {
            ArrayList<BUserInfo> loaded = new ArrayList<>();
            File userInfoConf = BEnvironment.getUserInfoConf();
            if (userInfoConf.exists()) {
                input = new FileInputStream(userInfoConf);
                byte[] bytes = FileUtils.toByteArray(input);
                parcel.unmarshall(bytes, 0, bytes.length);
                parcel.setDataPosition(0);
                ArrayList<BUserInfo> read =
                        parcel.createTypedArrayList(BUserInfo.CREATOR);
                if (read == null) {
                    throw new IOException("user.conf contains a null user list");
                }
                HashSet<Integer> seen = new HashSet<>();
                for (BUserInfo info : read) {
                    // Older builds could persist USER_ALL as a BUserInfo
                    // while installing system packages. Preserve that legacy
                    // record in user.conf, but never expose it as a virtual
                    // profile or migrate it into UserRegistryStore.
                    if (info == null
                            || (info.id < 0 && info.id != BUserHandle.USER_ALL)
                            || !seen.add(info.id)) {
                        throw new IOException("user.conf contains an invalid or duplicate user ID");
                    }
                    loaded.add(info);
                }
            }
            synchronized (mUserLock) {
                synchronized (mUsers) {
                    mUsers.clear();
                    for (BUserInfo info : loaded) {
                        mUsers.put(info.id, info);
                    }
                }
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to read legacy user.conf", e);
            return false;
        } finally {
            parcel.recycle();
            CloseUtils.close(input);
        }
    }

    private Set<Integer> discoverDirectoryUserIds() throws IOException {
        Set<Integer> ids = new HashSet<>();
        File virtualRoot = BEnvironment.getVirtualRoot();
        if (virtualRoot == null) {
            throw new IOException("virtual data root is unavailable");
        }
        collectNumericDirectoryIds(new File(virtualRoot, "data/user"), ids);
        collectNumericDirectoryIds(new File(virtualRoot, "data/user_de"), ids);
        File externalRoot = BEnvironment.getExternalVirtualRoot();
        if (externalRoot == null) {
            throw new IOException("external virtual root is unavailable during registry migration");
        }
        collectNumericDirectoryIds(new File(externalRoot, "storage/emulated"), ids);
        return ids;
    }

    private void collectNumericDirectoryIds(File root, Set<Integer> ids) throws IOException {
        if (!root.exists()) {
            return;
        }
        if (!root.isDirectory()) {
            throw new IOException("virtual-user evidence path is not a directory: " + root);
        }
        File[] entries = root.listFiles();
        if (entries == null) {
            throw new IOException("cannot enumerate virtual-user evidence path: " + root);
        }
        for (File entry : entries) {
            String name = entry.getName();
            if (!name.matches("[0-9]+") || !entry.isDirectory()) {
                continue;
            }
            try {
                ids.add(Integer.parseInt(name));
            } catch (NumberFormatException e) {
                throw new IOException("numeric user directory exceeds supported ID range: " + name, e);
            }
        }
    }
}
