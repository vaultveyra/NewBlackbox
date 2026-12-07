package top.niunaijun.blackbox.core.system.user;

import android.os.Parcel;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ParcelableContractRobolectricTest {
    @Test
    public void legacyUserInfoFieldOrderAndUserConfTypedListRemainCompatible() {
        assertEquals(0, BUserStatus.ENABLE.ordinal());
        assertEquals(1, BUserStatus.DISABLE.ordinal());

        BUserInfo source = new BUserInfo();
        source.id = 73;
        source.status = BUserStatus.DISABLE;
        source.name = "synthetic-legacy-user";
        source.createTime = 123456789L;

        Parcel direct = Parcel.obtain();
        try {
            source.writeToParcel(direct, 0);
            direct.setDataPosition(0);
            assertEquals(73, direct.readInt());
            assertEquals(1, direct.readInt());
            assertEquals("synthetic-legacy-user", direct.readString());
            assertEquals(123456789L, direct.readLong());
        } finally {
            direct.recycle();
        }

        // user.conf historically stores a typed list, not a bare BUserInfo.
        ArrayList<BUserInfo> legacyUsers = new ArrayList<>();
        legacyUsers.add(source);
        Parcel fileFixture = Parcel.obtain();
        Parcel restoredParcel = Parcel.obtain();
        try {
            fileFixture.writeTypedList(legacyUsers);
            byte[] legacyBytes = fileFixture.marshall();
            restoredParcel.unmarshall(legacyBytes, 0, legacyBytes.length);
            restoredParcel.setDataPosition(0);
            ArrayList<BUserInfo> restored =
                    restoredParcel.createTypedArrayList(BUserInfo.CREATOR);
            assertNotNull(restored);
            assertEquals(1, restored.size());
            assertEquals(source.id, restored.get(0).id);
            assertEquals(source.status, restored.get(0).status);
            assertEquals(source.name, restored.get(0).name);
            assertEquals(source.createTime, restored.get(0).createTime);
        } finally {
            fileFixture.recycle();
            restoredParcel.recycle();
        }
    }

    @Test
    public void legacyUserAllRecordRemainsParcelableButIsNotAValidVirtualId()
            throws Exception {
        BUserInfo legacySystemSelector = new BUserInfo();
        legacySystemSelector.id = -1;
        legacySystemSelector.status = BUserStatus.ENABLE;
        legacySystemSelector.name = "legacy-system-selector";

        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeTypedList(Arrays.asList(legacySystemSelector));
            byte[] bytes = parcel.marshall();
            parcel.setDataPosition(0);
            ArrayList<BUserInfo> restored =
                    parcel.createTypedArrayList(BUserInfo.CREATOR);
            assertNotNull(restored);
            assertEquals(1, restored.size());
            assertEquals(-1, restored.get(0).id);
            assertEquals("legacy-system-selector", restored.get(0).name);
            // The allocator's explicit-ID contract rejects every negative ID.
            UserRegistryStore store = new UserRegistryStore(
                    new java.io.File("/tmp/legacy-user-all-is-not-registered.bin"),
                    new MemoryStorage());
            store.loadOrMigrate(
                    Collections.<Integer>emptyList(),
                    Collections.<Integer>emptyList());
            assertEquals(UserRegistryStore.ADMISSION_REJECTED,
                    store.reserveExplicitUserId(-1));
        } finally {
            parcel.recycle();
        }
    }

    @Test
    public void deletionResultUsesFrozenFieldOrderAndRoundTrips() {
        BUserDeletionResult source = new BUserDeletionResult(
                12,
                41L,
                BUserDeletionResult.STATUS_PARTIAL_RETRYABLE,
                BUserDeletionResult.STAGE_SUBSYSTEMS_PURGED,
                true,
                "SUBSYSTEM_CLEANUP_INCOMPLETE",
                Arrays.asList("account-manager", "location-manager"));

        Parcel parcel = Parcel.obtain();
        try {
            source.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);

            assertEquals(12, parcel.readInt());
            assertEquals(41L, parcel.readLong());
            assertEquals(BUserDeletionResult.STATUS_PARTIAL_RETRYABLE, parcel.readInt());
            assertEquals(BUserDeletionResult.STAGE_SUBSYSTEMS_PURGED, parcel.readInt());
            assertEquals(1, parcel.readInt());
            assertEquals("SUBSYSTEM_CLEANUP_INCOMPLETE", parcel.readString());
            assertEquals(Arrays.asList("account-manager", "location-manager"),
                    parcel.createStringArrayList());

            parcel.setDataPosition(0);
            BUserDeletionResult restored =
                    BUserDeletionResult.CREATOR.createFromParcel(parcel);
            assertEquals(source.userId, restored.userId);
            assertEquals(source.operationId, restored.operationId);
            assertEquals(source.statusCode, restored.statusCode);
            assertEquals(source.completedStage, restored.completedStage);
            assertEquals(source.retryable, restored.retryable);
            assertEquals(source.errorCode, restored.errorCode);
            assertEquals(source.failedComponents, restored.failedComponents);
        } finally {
            parcel.recycle();
        }
    }

    @Test
    public void successRequiresVerifiedNonRetryableCompletion() {
        assertInvalidResult(
                BUserDeletionResult.STATUS_SUCCESS,
                BUserDeletionResult.STAGE_PACKAGES_UNINSTALLED,
                false, null, Collections.<String>emptyList());
        assertInvalidResult(
                BUserDeletionResult.STATUS_SUCCESS,
                BUserDeletionResult.STAGE_VERIFIED,
                true, null, Collections.<String>emptyList());

        BUserDeletionResult valid = new BUserDeletionResult(
                4, 9L, BUserDeletionResult.STATUS_SUCCESS,
                BUserDeletionResult.STAGE_VERIFIED,
                false, null, Collections.<String>emptyList());
        assertEquals(BUserDeletionResult.STATUS_SUCCESS, valid.statusCode);
    }

    @Test
    public void inProgressAndRetryableResultsCannotClaimVerifiedCompletion() {
        assertInvalidResult(
                BUserDeletionResult.STATUS_IN_PROGRESS,
                BUserDeletionResult.STAGE_VERIFIED,
                false, null, Collections.<String>emptyList());
        assertInvalidResult(
                BUserDeletionResult.STATUS_PARTIAL_RETRYABLE,
                BUserDeletionResult.STAGE_VERIFIED,
                true, "CLEANUP_INCOMPLETE", Arrays.asList("accounts"));
        assertInvalidResult(
                BUserDeletionResult.STATUS_IN_PROGRESS,
                BUserDeletionResult.STAGE_PROCESSES_STOPPED,
                true, null, Collections.<String>emptyList());
    }

    private static final class MemoryStorage implements UserRegistryStore.Storage {
        private byte[] bytes;

        @Override
        public byte[] read(java.io.File file) {
            return bytes == null ? null : bytes.clone();
        }

        @Override
        public void writeAtomically(java.io.File file, byte[] value) {
            bytes = value.clone();
        }
    }

    private static void assertInvalidResult(int status, int stage,
                                            boolean retryable, String error,
                                            java.util.List<String> failures) {
        try {
            new BUserDeletionResult(4, 9L, status, stage,
                    retryable, error, failures);
            fail("invalid deletion result should be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected contract rejection.
        }
    }
}
