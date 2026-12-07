package top.niunaijun.blackbox.fake.frameworks;

import android.os.DeadObjectException;
import android.os.RemoteException;
import android.util.Log;

import java.util.Collections;
import java.util.List;

import top.niunaijun.blackbox.core.system.ServiceManager;
import top.niunaijun.blackbox.core.system.user.BUserInfo;
import top.niunaijun.blackbox.core.system.user.BUserDeletionResult;
import top.niunaijun.blackbox.core.system.user.IBUserManagerService;
import top.niunaijun.blackbox.utils.Slog;


public class BUserManager extends BlackManager<IBUserManagerService> {
    private static final String TAG = "BUserManager";
    private static final BUserManager sUserManager = new BUserManager();

    public static BUserManager get() {
        return sUserManager;
    }

    @Override
    protected String getServiceName() {
        return ServiceManager.USER_MANAGER;
    }

    public BUserInfo createUser(int userId) {
        try {
            IBUserManagerService service = getService();
            if (service != null) {
                return service.createUser(userId);
            } else {
                Slog.w(TAG, "UserManager service is null, cannot create user");
            }
        } catch (DeadObjectException e) {
            Slog.w(TAG, "UserManager service died during createUser, clearing cache and retrying", e);
            clearServiceCache();
            try {
                Thread.sleep(100);
                IBUserManagerService service = getService();
                if (service != null) {
                    return service.createUser(userId);
                }
            } catch (Exception retryException) {
                Slog.e(TAG, "Failed to create user after retry", retryException);
            }
        } catch (RemoteException e) {
            Slog.e(TAG, "RemoteException in createUser", e);
        } catch (Exception e) {
            Slog.e(TAG, "Unexpected error in createUser", e);
        }
        return null;
    }

    /**
     * Allocates one monotonic virtual-user ID. Do not retry after DeadObjectException:
     * the service may already have durably reserved the ID before its reply was lost.
     */
    public BUserInfo createUserWithNextId() {
        try {
            IBUserManagerService service = getService();
            if (service != null) {
                return service.createUserWithNextId();
            }
            Slog.w(TAG, "UserManager service is null, cannot allocate user ID");
        } catch (DeadObjectException e) {
            Slog.w(TAG, "UserManager service died during ID allocation; not retrying to avoid consuming another ID", e);
            clearServiceCache();
        } catch (RemoteException e) {
            Slog.e(TAG, "RemoteException in createUserWithNextId", e);
        } catch (Exception e) {
            Slog.e(TAG, "Unexpected error in createUserWithNextId", e);
        }
        return null;
    }

    /**
     * Result-bearing deletion call. Do not retry a DeadObjectException here:
     * the durable operation may already have advanced and is safely retried by
     * a later explicit request using the same user ID and persisted operationId.
     */
    public BUserDeletionResult deleteUserWithResult(int userId) {
        try {
            IBUserManagerService service = getService();
            if (service == null) {
                throw new IllegalStateException("UserManager service is unavailable");
            }
            return service.deleteUserWithResult(userId);
        } catch (DeadObjectException e) {
            clearServiceCache();
            throw new IllegalStateException(
                    "UserManager died during deletion; query/retry the durable operation", e);
        } catch (RemoteException e) {
            throw new IllegalStateException("User deletion outcome is unavailable", e);
        }
    }

    public void deleteUser(int userId) {
        BUserDeletionResult result = deleteUserWithResult(userId);
        if (result.statusCode != BUserDeletionResult.STATUS_SUCCESS
                && result.statusCode != BUserDeletionResult.STATUS_ALREADY_DELETED) {
            throw new IllegalStateException("User deletion is incomplete: "
                    + result.statusCode + " / " + result.errorCode);
        }
    }

    public List<BUserInfo> getUsers() {
        try {
            IBUserManagerService service = getService();
            if (service != null) {
                return service.getUsers();
            } else {
                Slog.w(TAG, "UserManager service is null, returning empty list");
            }
        } catch (DeadObjectException e) {
            Slog.w(TAG, "UserManager service died during getUsers, clearing cache and retrying", e);
            clearServiceCache();
            try {
                Thread.sleep(100);
                IBUserManagerService service = getService();
                if (service != null) {
                    return service.getUsers();
                }
            } catch (Exception retryException) {
                Slog.e(TAG, "Failed to get users after retry", retryException);
            }
        } catch (RemoteException e) {
            Slog.e(TAG, "RemoteException in getUsers", e);
        } catch (Exception e) {
            Slog.e(TAG, "Unexpected error in getUsers", e);
        }
        return Collections.emptyList();
    }
}
