package top.niunaijun.blackbox.core.system.user;

import android.os.Parcel;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class RegistryParcelableInstrumentationTest {
    @Test
    public void legacyBUserInfoParcelFieldOrderAndStatusOrdinalsRemainStable() {
        assertEquals(0, BUserStatus.ENABLE.ordinal());
        assertEquals(1, BUserStatus.DISABLE.ordinal());

        BUserInfo source = new BUserInfo();
        source.id = 73;
        source.status = BUserStatus.DISABLE;
        source.name = "synthetic-legacy-user";
        source.createTime = 123456789L;

        Parcel parcel = Parcel.obtain();
        try {
            source.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);

            // Assert the historical field order independently of CREATOR.
            assertEquals(73, parcel.readInt());
            assertEquals(1, parcel.readInt());
            assertEquals("synthetic-legacy-user", parcel.readString());
            assertEquals(123456789L, parcel.readLong());

            parcel.setDataPosition(0);
            BUserInfo restored = BUserInfo.CREATOR.createFromParcel(parcel);
            assertEquals(source.id, restored.id);
            assertEquals(source.status, restored.status);
            assertEquals(source.name, restored.name);
            assertEquals(source.createTime, restored.createTime);
        } finally {
            parcel.recycle();
        }
    }

    @Test
    public void deletionResultParcelableRoundTripsFrozenFieldOrderAndBounds() {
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
    public void inProgressAndRetryableResultsCannotClaimVerifiedCompletion() {
        try {
            new BUserDeletionResult(
                    4, 9L, BUserDeletionResult.STATUS_IN_PROGRESS,
                    BUserDeletionResult.STAGE_VERIFIED,
                    false, null, Collections.<String>emptyList());
            fail("IN_PROGRESS cannot claim VERIFIED");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }

        try {
            new BUserDeletionResult(
                    4, 9L, BUserDeletionResult.STATUS_PARTIAL_RETRYABLE,
                    BUserDeletionResult.STAGE_VERIFIED,
                    true, "CLEANUP_INCOMPLETE", Arrays.asList("accounts"));
            fail("PARTIAL_RETRYABLE cannot claim VERIFIED");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }

        try {
            new BUserDeletionResult(
                    4, 9L, BUserDeletionResult.STATUS_IN_PROGRESS,
                    BUserDeletionResult.STAGE_PROCESSES_STOPPED,
                    true, null, Collections.<String>emptyList());
            fail("IN_PROGRESS is not a retryable terminal result");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    @Test
    public void successfulDeletionResultRequiresVerifiedNonRetryableCompletion() {
        try {
            new BUserDeletionResult(
                    4, 9L, BUserDeletionResult.STATUS_SUCCESS,
                    BUserDeletionResult.STAGE_PACKAGES_UNINSTALLED,
                    false, null, Collections.<String>emptyList());
            fail("SUCCESS before VERIFIED must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }

        try {
            new BUserDeletionResult(
                    4, 9L, BUserDeletionResult.STATUS_SUCCESS,
                    BUserDeletionResult.STAGE_VERIFIED,
                    true, null, Collections.<String>emptyList());
            fail("retryable SUCCESS must be rejected");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }

        BUserDeletionResult verified = new BUserDeletionResult(
                4, 9L, BUserDeletionResult.STATUS_SUCCESS,
                BUserDeletionResult.STAGE_VERIFIED,
                false, null, Collections.<String>emptyList());
        assertEquals(BUserDeletionResult.STATUS_SUCCESS, verified.statusCode);
    }
}
