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
    private static BUserManagerService sService = new BUserManagerService();
    public final HashMap<Integer, BUserInfo> mUsers = new HashMap<>();
    public final Object mUserLock = new Object();
    private UserRegistryStore mRegistry;

    public static BUserManagerService get() {
        return sService;
    }

    @Override
    public void systemReady() {
        if (!scanUserL()) {
            Log.e("BUserManagerService", "Registry migration stopped: legacy user.conf is unreadable");
            return;
        }
        try {
            Set<Integer> legacyIds = new HashSet<>();
            synchronized (mUsers) {
                legacyIds.addAll(mUsers.keySet());
            }
            Set<Integer> directoryIds = discoverDirectoryUserIds();
            UserRegistryStore registry =
                    new UserRegistryStore(BEnvironment.getUserRegistryConf());
            registry.loadOrMigrate(legacyIds, directoryIds);
            mRegistry = registry;
            Log.i("BUserManagerService", "Virtual-user registry loaded; highWater="
                    + registry.getHighWaterUserId());
            Log.w("BUserManagerService",
                    "One-time legacy limitation: IDs deleted before migration with every record and directory trace removed cannot be reconstructed.");
        } catch (Exception e) {
            mRegistry = null;
            Log.e("BUserManagerService", "Virtual-user registry migration failed closed", e);
        }
    }

    @Override
    public BUserInfo getUserInfo(int userId) {
        synchronized (mUserLock) {
            return mUsers.get(userId);
        }
    }

    @Override
    public boolean exists(int userId) {
        synchronized (mUsers) {
            return mUsers.get(userId) != null;
        }
    }

    @Override
    public BUserInfo createUser(int userId) throws RemoteException {
        synchronized (mUserLock) {
            if (exists(userId)) {
                return getUserInfo(userId);
            }
            return createUserLocked(userId);
        }
    }

    @Override
    public List<BUserInfo> getUsers() {
        synchronized (mUsers) {
            ArrayList<BUserInfo> bUsers = new ArrayList<>();
            for (BUserInfo value : mUsers.values()) {
                if (value.id >= 0) {
                    bUsers.add(value);
                }
            }
            return bUsers;
        }
    }

    public List<BUserInfo> getAllUsers() {
        synchronized (mUsers) {
            return new ArrayList<>(mUsers.values());
        }
    }

    @Override
    public void deleteUser(int userId) throws RemoteException {
        synchronized (mUserLock) {
            synchronized (mUsers) {
                BPackageManagerService.get().deleteUser(userId);

                mUsers.remove(userId);
                saveUserInfoLocked();
                FileUtils.deleteDir(BEnvironment.getUserDir(userId));
                FileUtils.deleteDir(BEnvironment.getExternalUserDir(userId));
            }
        }
    }

    private BUserInfo createUserLocked(int userId) {
        BUserInfo bUserInfo = new BUserInfo();
        bUserInfo.id = userId;
        bUserInfo.status = BUserStatus.ENABLE;
        mUsers.put(userId, bUserInfo);
        synchronized (mUsers) {
            saveUserInfoLocked();
        }
        return bUserInfo;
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
                e.printStackTrace();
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
        InputStream is = null;
        try {
            ArrayList<BUserInfo> loaded = new ArrayList<>();
            File userInfoConf = BEnvironment.getUserInfoConf();
            if (userInfoConf.exists()) {
                is = new FileInputStream(userInfoConf);
                byte[] bytes = FileUtils.toByteArray(is);
                parcel.unmarshall(bytes, 0, bytes.length);
                parcel.setDataPosition(0);
                ArrayList<BUserInfo> loadUsers =
                        parcel.createTypedArrayList(BUserInfo.CREATOR);
                if (loadUsers == null) {
                    throw new IOException("user.conf contains a null user list");
                }
                HashSet<Integer> seen = new HashSet<>();
                for (BUserInfo info : loadUsers) {
                    if (info == null || info.id < 0 || !seen.add(info.id)) {
                        throw new IOException("user.conf contains an invalid or duplicate user ID");
                    }
                    loaded.add(info);
                }
            }
            // Preserve the established lock order (mUserLock -> mUsers)
            // while publishing the fully-read snapshot. No file I/O occurs
            // inside either monitor.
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
            Log.e("BUserManagerService", "Failed to read legacy user.conf", e);
            return false;
        } finally {
            parcel.recycle();
            CloseUtils.close(is);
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
