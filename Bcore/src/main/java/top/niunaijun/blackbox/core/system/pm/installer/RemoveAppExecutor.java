package top.niunaijun.blackbox.core.system.pm.installer;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.pm.BPackageSettings;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.utils.FileUtils;

public class RemoveAppExecutor implements Executor {
    @Override
    public int exec(BPackageSettings ps, InstallOption option, int userId) {
        if (ps == null || ps.pkg == null || ps.pkg.packageName == null) {
            return -1;
        }
        return FileUtils.deleteDirVerifiedUnderRoot(
                BEnvironment.getAppDir(ps.pkg.packageName),
                BEnvironment.getAppRootDir()) ? 0 : -2;
    }
}
