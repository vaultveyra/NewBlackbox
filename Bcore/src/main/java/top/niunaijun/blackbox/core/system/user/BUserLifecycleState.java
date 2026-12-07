package top.niunaijun.blackbox.core.system.user;

/**
 * Stable persisted virtual-user lifecycle codes. Do not use Enum.ordinal()
 * for this contract; codes are persisted in user-registry.bin.
 */
public final class BUserLifecycleState {
    public static final int PROVISIONING = 0;
    public static final int ACTIVE = 1;
    public static final int DELETING = 2;
    public static final int DELETE_FAILED_RETRYABLE = 3;
    public static final int DELETED = 4;

    private BUserLifecycleState() {
    }
}
