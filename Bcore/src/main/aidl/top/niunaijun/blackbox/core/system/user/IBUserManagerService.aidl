// IBUserManagerService.aidl
package top.niunaijun.blackbox.core.system.user;

// Declare any non-default types here with import statements
import top.niunaijun.blackbox.core.system.user.BUserInfo;
import top.niunaijun.blackbox.core.system.user.BUserDeletionResult;
import java.util.List;


interface IBUserManagerService {
    BUserInfo getUserInfo(int userId);
    boolean exists(int userId);
    BUserInfo createUser(int userId);
    BUserInfo createUserWithNextId();
    List<BUserInfo> getUsers();
    BUserDeletionResult deleteUserWithResult(int userId);
    void deleteUser(int userId);
}
