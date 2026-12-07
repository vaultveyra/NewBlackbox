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

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.utils.CloseUtils;
import top.niunaijun.blackbox.utils.FileUtils;

public class BUserManagerService extends IBUserManagerService.Stub implements ISystemService {
    private static final String TAG = "BUserManagerService";
    private static BUserManagerService sService = new BUserManagerService();

    public final HashMap<Integer, BUserInfo> mUsers = new HashMap<>();
    public final Object mUserLock = new Object();

    private final Object mUserOperationLock = new Object();
    private volatile boolean mRegistryReady;
    private UserRegistryStore mRegistry;

    public static BUserManagerService get() {
        return sService;
    }

    @Override
    public void systemReady() {
        mRegistryReady = false;
        if (!scanUserL()) {
            Log.e(TAG, "User registry is unavailable because legacy user.conf could not be read");
            return;
        }
        try {
            Set<Integer> legacyIds = new HashSet<>();
            synchronized (mUserLock) {
                legacyIds.addAll(mUsers.keySet());
            }
            Set<Integer> directoryIds = discoverDirectoryUserIds();
            UserRegistryStore registry =
                    new UserRegistryStore(BEnvironment.getUserRegistryConf());
            registry.loadOrMigrate(legacyIds, directoryIds);
            mRegistry = registry;
            mRegistryReady = true;
            Log.i(TAG, "Virtual-user registry loaded; highWater="
                    + registry.getHighWaterUserId());
        } catch (Exception e) {
            mRegistry = null;
            mRegistryReady = false;
            Log.e(TAG, "Virtual-user registry load/migration failed closed", e);
        }
    }

    @Override
    public BUserInfo getUserInfo(int userId) {
        if (!isRegistryReady() || userId < 0 || !isRegistryActive(userId)) {
            return null;
        }
        synchronized (mUserLock) {
            return mUsers.get(userId);
        }
    }

    @Override
    public boolean exists(int userId) {
        if (!isRegistryReady() || userId < 0 || !isRegistryActive(userId)) {
            return false;
        }
        synchronized (mUserLock) {
            return mUsers.containsKey(userId);
        }
    }

    @Override
    public BUserInfo createUser(int userId) throws RemoteException {
        if (!isRegistryReady() || userId < 0) {
            return null;
        }
        synchronized (mUserOperationLock) {
            BUserInfo existing = getUserInfo(userId);
            if (existing != null) {
                return existing;
            }
            try {
                int admission = mRegistry.reserveExplicitUserId(userId);
                if (admission != UserRegistryStore.ADMISSION_RESERVED) {
                    // An ACTIVE registry row without its matching user.conf
                    // record is an inconsistency, not permission to recreate.
                    return null;
                }
                return persistAndActivateReservedUser(userId);
            } catch (IOException e) {
                Log.e(TAG, "Explicit virtual-user admission failed", e);
                return null;
            }
        }
    }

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

        ArrayList<BUserInfo> snapshot = new ArrayList<>();
        synchronized (mUserLock) {
            if (mUsers.containsKey(userId)) {
                return null;
            }
            snapshot.addAll(mUsers.values());
        }
        snapshot.add(created);

        // user.conf must commit before the registry promotes PROVISIONING to
        // ACTIVE. A failed second commit leaves a burned PROVISIONING ID that
        // startup can reconcile only against this exact user.conf record.
        if (!saveUserInfoSnapshot(snapshot)) {
            return null;
        }
        try {
            if (!mRegistry.markUserActive(userId)) {
                return null;
            }
        } catch (IOException e) {
            Log.e(TAG, "Could not commit ACTIVE lifecycle state; ID remains reserved", e);
            return null;
        }

        synchronized (mUserLock) {
            if (mUsers.containsKey(userId)) {
                return mUsers.get(userId);
            }
            mUsers.put(userId, created);
        }
        return created;
    }

    @Override
    public List<BUserInfo> getUsers() {
        ArrayList<BUserInfo> snapshot = snapshotUsers();
        if (!isRegistryReady()) {
            return new ArrayList<>();
        }
        ArrayList<BUserInfo> active = new ArrayList<>();
        for (BUserInfo info : snapshot) {
            if (isRegistryActive(info.id)) {
                active.add(info);
            }
        }
        return active;
    }

    public List<BUserInfo> getAllUsers() {
        return getUsers();
    }

    /**
     * Legacy destructive entry point retained for source compatibility.
     * Stage C0 does not claim that this method is the verified Stage 9.44
     * coordinator; C2 must replace it with the result-bearing coordinator.
     */
    @Override
    public void deleteUser(int userId) throws RemoteException {
        if (!isRegistryReady() || userId < 0 || !exists(userId)) {
            return;
        }
        synchronized (mUserOperationLock) {
            // Keep the legacy call order, but never hold mUserLock/mUsers while
            // invoking package-manager Binder/service work or touching disk.
            BPackageManagerService.get().deleteUser(userId);

            ArrayList<BUserInfo> remaining = new ArrayList<>();
            for (BUserInfo info : snapshotUsers()) {
                if (info.id != userId) {
                    remaining.add(info);
                }
            }
            if (!saveUserInfoSnapshot(remaining)) {
                Log.e(TAG, "Legacy deletion is partial: user.conf commit failed for " + userId);
                return;
            }

            synchronized (mUserLock) {
                mUsers.remove(userId);
            }
            FileUtils.deleteDir(BEnvironment.getUserDir(userId));
            FileUtils.deleteDir(BEnvironment.getExternalUserDir(userId));
            // The registry high-water mark is deliberately retained. The
            // legacy void deletion path does not mark lifecycle DELETED:
            // Stage C2 must verify all Stage 9.44 postconditions first.
        }
    }

    private ArrayList<BUserInfo> snapshotUsers() {
        synchronized (mUserLock) {
            return new ArrayList<>(mUsers.values());
        }
    }

    private boolean isRegistryReady() {
        return mRegistryReady && mRegistry != null;
    }

    private boolean isRegistryActive(int userId) {
        UserRegistryStore registry = mRegistry;
        if (!mRegistryReady || registry == null) {
            return false;
        }
        try {
            return registry.isUserActive(userId);
        } catch (IOException e) {
            Log.e(TAG, "Lifecycle lookup failed closed for user " + userId, e);
            return false;
        }
    }

    private boolean scanUserL() {
        File userInfoConf = BEnvironment.getUserInfoConf();
        ArrayList<BUserInfo> loaded = new ArrayList<>();
        Parcel parcel = Parcel.obtain();
        InputStream input = null;
        try {
            if (userInfoConf.exists()) {
                input = new FileInputStream(userInfoConf);
                byte[] bytes = FileUtils.toByteArray(input);
                parcel.unmarshall(bytes, 0, bytes.length);
                parcel.setDataPosition(0);
                ArrayList<BUserInfo> read = parcel.createTypedArrayList(BUserInfo.CREATOR);
                if (read == null) {
                    throw new IOException("user.conf contains a null user list");
                }
                HashSet<Integer> seen = new HashSet<>();
                for (BUserInfo info : read) {
                    if (info == null || info.id < 0 || !seen.add(info.id)) {
                        throw new IOException("user.conf contains an invalid or duplicate user ID");
                    }
                    loaded.add(info);
                }
            }
            synchronized (mUserLock) {
                mUsers.clear();
                for (BUserInfo info : loaded) {
                    mUsers.put(info.id, info);
                }
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to read legacy user.conf; registry migration stopped", e);
            return false;
        } finally {
            parcel.recycle();
            CloseUtils.close(input);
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
            return true;
        } catch (IOException e) {
            if (output != null) {
                atomicFile.failWrite(output);
            }
            Log.e(TAG, "Could not persist virtual-user record snapshot", e);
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
