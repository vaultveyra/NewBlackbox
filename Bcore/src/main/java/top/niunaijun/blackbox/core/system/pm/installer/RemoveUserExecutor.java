package top.niunaijun.blackbox.core.system.pm.installer;

import java.io.File;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.pm.BPackageSettings;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.utils.FileUtils;

public class RemoveUserExecutor implements Executor {

    @Override
    public int exec(BPackageSettings ps, InstallOption option, int userId) {
        if (ps == null || ps.pkg == null || ps.pkg.packageName == null || userId < 0) {
            return -1;
        }
        String packageName = ps.pkg.packageName;
        File credentialEncryptedRoot = BEnvironment.getUserDir(userId);
        File deviceEncryptedRoot = new File(
                BEnvironment.getVirtualRoot(), "data/user_de/" + userId);
        File externalUserRoot = BEnvironment.getExternalUserDir(userId);

        if (!FileUtils.deleteDirVerifiedUnderRoot(
                BEnvironment.getDataDir(packageName, userId), credentialEncryptedRoot)) {
            return -2;
        }
        if (!FileUtils.deleteDirVerifiedUnderRoot(
                BEnvironment.getDeDataDir(packageName, userId), deviceEncryptedRoot)) {
            return -3;
        }
        if (!FileUtils.deleteDirVerifiedUnderRoot(
                BEnvironment.getExternalDataDir(packageName, userId), externalUserRoot)) {
            return -4;
        }
        if (!FileUtils.deleteDirVerifiedUnderRoot(
                BEnvironment.getExternalObbDir(packageName, userId), externalUserRoot)) {
            return -5;
        }
        return 0;
    }
}
