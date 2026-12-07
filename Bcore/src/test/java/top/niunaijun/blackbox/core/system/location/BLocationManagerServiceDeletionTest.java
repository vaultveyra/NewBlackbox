package top.niunaijun.blackbox.core.system.location;

import android.os.Binder;
import android.os.IBinder;
import android.util.AtomicFile;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import top.niunaijun.blackbox.core.system.user.BUserManagerService;
import top.niunaijun.blackbox.entity.location.BLocation;
import top.niunaijun.blackbox.fake.frameworks.BLocationManager;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class BLocationManagerServiceDeletionTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    private BLocationManagerService mService;
    private ExecutorService mExecutor;

    private TestUserAccess createUserAccess(int... userIds) {
        TestUserAccess access = new TestUserAccess();
        for (int userId : userIds) {
            access.activate(userId);
        }
        return access;
    }

    private BLocationManagerService createService(TestUserAccess access,
                                                  TestFilePersistence persistence,
                                                  QueuePoster poster,
                                                  AtomicInteger notifications) {
        mExecutor = Executors.newCachedThreadPool();
        mService = new BLocationManagerService(access, persistence, mExecutor,
                poster, (listener, location) -> notifications.incrementAndGet());
        return mService;
    }

    @After
    public void tearDown() {
        if (mService != null) {
            mService.shutdownForTest();
        }
        if (mExecutor != null) {
            mExecutor.shutdownNow();
        }
    }

    @Test
    public void nullLocationWorkerSleepsAndStopsOnExactUserRemoval() throws Exception {
        TestUserAccess access = createUserAccess(1);
        TestFilePersistence persistence = new TestFilePersistence(
                new File(temporaryFolder.getRoot(), "fake-location-null.conf"));
        QueuePoster poster = new QueuePoster();
        BLocationManagerService service = createService(
                access, persistence, poster, new AtomicInteger());
        IBinder listener = new Binder();

        service.requestLocationUpdates(listener, "com.example.alpha", 1);
        LocationRecord record = service.getListenerRecordForTest(listener);
        assertNotNull(record);

        Thread.sleep(150L);
        assertTrue("null location must sleep rather than hot-spin",
                record.getLoopIterations() <= 3);

        access.deactivate(1);
        assertTrue(service.removeUserForDeletion(1, 2000L));
        assertTrue(record.awaitFinished(2, TimeUnit.SECONDS));
        assertEquals(0, service.listenerCountForTest());
        assertFalse(service.hasUserConfigForTest(1));
    }

    @Test
    public void queuedCallbackIsSuppressedAfterUserCancellation() throws Exception {
        TestUserAccess access = createUserAccess(4);
        TestFilePersistence persistence = new TestFilePersistence(
                new File(temporaryFolder.getRoot(), "fake-location-callback.conf"));
        QueuePoster poster = new QueuePoster();
        AtomicInteger notifications = new AtomicInteger();
        BLocationManagerService service = createService(
                access, persistence, poster, notifications);

        service.setPattern(4, "com.example.alpha", BLocationManager.OWN_MODE);
        service.setLocation(4, "com.example.alpha", new BLocation(11.0, 22.0));
        IBinder listener = new Binder();
        service.requestLocationUpdates(listener, "com.example.alpha", 4);

        Runnable queued = poster.awaitNext(2, TimeUnit.SECONDS);
        assertNotNull("worker should enqueue a synthetic callback", queued);

        access.deactivate(4);
        assertTrue(service.removeUserForDeletion(4, 2000L));
        queued.run();

        assertEquals(0, notifications.get());
        assertEquals(0, service.listenerCountForTest());
        assertFalse(service.hasPersistedUserConfigForTest(4));
    }

    @Test
    public void deletingOneUserPreservesSiblingAndGlobalConfiguration() throws Exception {
        TestUserAccess access = createUserAccess(7, 8);
        TestFilePersistence persistence = new TestFilePersistence(
                new File(temporaryFolder.getRoot(), "fake-location-siblings.conf"));
        BLocationManagerService service = createService(
                access, persistence, new QueuePoster(), new AtomicInteger());

        service.setGlobalLocation(new BLocation(51.5, 7.4));
        service.setPattern(7, "com.example.alpha", BLocationManager.OWN_MODE);
        service.setLocation(7, "com.example.alpha", new BLocation(10.0, 20.0));
        service.setPattern(8, "com.example.beta", BLocationManager.GLOBAL_MODE);

        access.deactivate(7);
        assertTrue(service.removeUserForDeletion(7, 2000L));

        assertFalse(service.hasUserConfigForTest(7));
        assertTrue(service.hasUserConfigForTest(8));
        assertEquals(BLocationManager.GLOBAL_MODE,
                service.getPattern(8, "com.example.beta"));
        assertEquals(51.5, service.getGlobalLocation().getLatitude(), 0.0001);
        assertEquals(7.4, service.getGlobalLocation().getLongitude(), 0.0001);
        assertFalse(service.hasPersistedUserConfigForTest(7));
        assertTrue(service.hasPersistedUserConfigForTest(8));
    }

    @Test
    public void atomicWriteFailureRestoresInMemoryBucketAndRetrySucceeds() throws Exception {
        TestUserAccess access = createUserAccess(12, 13);
        TestFilePersistence persistence = new TestFilePersistence(
                new File(temporaryFolder.getRoot(), "fake-location-rollback.conf"));
        BLocationManagerService service = createService(
                access, persistence, new QueuePoster(), new AtomicInteger());

        service.setPattern(12, "com.example.alpha", BLocationManager.OWN_MODE);
        service.setLocation(12, "com.example.alpha", new BLocation(1.0, 2.0));
        service.setPattern(13, "com.example.beta", BLocationManager.GLOBAL_MODE);
        persistence.failNextWrite = true;

        access.deactivate(12);
        assertFalse(service.removeUserForDeletion(12, 2000L));
        assertTrue("failed write must restore the in-memory bucket",
                service.hasUserConfigForTest(12));
        assertTrue("AtomicFile failWrite must preserve the prior file",
                service.hasPersistedUserConfigForTest(12));
        assertTrue(service.hasPersistedUserConfigForTest(13));

        assertTrue(service.removeUserForDeletion(12, 2000L));
        assertFalse(service.hasUserConfigForTest(12));
        assertTrue(service.hasUserConfigForTest(13));
        assertFalse(service.hasPersistedUserConfigForTest(12));
    }

    @Test
    public void readersSeeOnlyPublishedConfigWhileAtomicWriteIsInFlight() throws Exception {
        TestUserAccess access = createUserAccess(16);
        TestFilePersistence persistence = new TestFilePersistence(
                new File(temporaryFolder.getRoot(), "fake-location-publish.conf"));
        BLocationManagerService service = createService(
                access, persistence, new QueuePoster(), new AtomicInteger());
        persistence.blockNextWrite();
        // Capture the synchronization handles before the worker consumes and
        // clears the one-shot barrier fields inside ConfigPersistence.write().
        CountDownLatch writeStarted = persistence.writeStarted;
        CountDownLatch allowWrite = persistence.allowWrite;

        AtomicReference<Throwable> writeFailure = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            try {
                service.setPattern(16, "com.example.alpha", BLocationManager.OWN_MODE);
            } catch (Throwable failure) {
                writeFailure.set(failure);
            }
        });
        writer.start();

        assertTrue("writer must reach the AtomicFile barrier",
                writeStarted.await(2, TimeUnit.SECONDS));
        assertEquals("uncommitted candidate must remain invisible",
                BLocationManager.CLOSE_MODE,
                service.getPattern(16, "com.example.alpha"));

        allowWrite.countDown();
        writer.join(2000L);
        assertFalse("config writer should finish after release", writer.isAlive());
        assertNull(writeFailure.get());
        assertEquals(BLocationManager.OWN_MODE,
                service.getPattern(16, "com.example.alpha"));
    }

    @Test
    public void binderDeathCancelsOnlyItsListenerAndRemoveIsIdempotent() throws Exception {
        TestUserAccess access = createUserAccess(21, 22);
        TestFilePersistence persistence = new TestFilePersistence(
                new File(temporaryFolder.getRoot(), "fake-location-death.conf"));
        BLocationManagerService service = createService(
                access, persistence, new QueuePoster(), new AtomicInteger());
        IBinder first = new Binder();
        IBinder sibling = new Binder();

        service.requestLocationUpdates(first, "com.example.alpha", 21);
        service.requestLocationUpdates(sibling, "com.example.beta", 22);
        LocationRecord record = service.getListenerRecordForTest(first);
        assertNotNull(record);
        assertNotNull(record.deathRecipient);

        record.deathRecipient.binderDied();
        assertTrue(record.awaitFinished(2, TimeUnit.SECONDS));
        assertNull(service.getListenerRecordForTest(first));
        assertNotNull(service.getListenerRecordForTest(sibling));

        service.removeUpdates(first);
        service.removeUpdates(first);
        assertEquals(1, service.listenerCountForTest());
        service.removeUpdates(sibling);
    }

    @Test
    public void duplicateUserRemovalIsIdempotentAndReadbackRemainsAuthoritative()
            throws Exception {
        TestUserAccess access = createUserAccess(30);
        TestFilePersistence persistence = new TestFilePersistence(
                new File(temporaryFolder.getRoot(), "fake-location-idempotent.conf"));
        BLocationManagerService service = createService(
                access, persistence, new QueuePoster(), new AtomicInteger());

        service.setPattern(30, "com.example.alpha", BLocationManager.OWN_MODE);
        access.deactivate(30);

        assertTrue(service.removeUserForDeletion(30, 2000L));
        assertTrue(service.removeUserForDeletion(30, 2000L));
        assertFalse(service.hasPersistedUserConfigForTest(30));
        assertFalse(service.hasUserConfigForTest(30));
    }

    private static final class TestUserAccess implements BLocationManagerService.UserAccess {
        private final Object lock = new Object();
        private final Set<Integer> active = new HashSet<>();

        void activate(int userId) {
            synchronized (lock) {
                active.add(userId);
            }
        }

        void deactivate(int userId) {
            synchronized (lock) {
                active.remove(userId);
            }
        }

        @Override
        public boolean isActive(int userId) {
            synchronized (lock) {
                return active.contains(userId);
            }
        }

        @Override
        public <T> T withActiveUser(int userId,
                                    BUserManagerService.ActiveUserOperation<T> operation)
                throws Exception {
            synchronized (lock) {
                if (!active.contains(userId)) {
                    throw new SecurityException("synthetic user is not ACTIVE");
                }
            }
            // Model a lease: keep only the admission decision under the lock.
            // Running the callback outside the monitor allows Binder re-entry.
            return operation.run();
        }
    }

    private static final class TestFilePersistence
            implements BLocationManagerService.ConfigPersistence {
        private final File file;
        volatile boolean failNextWrite;
        volatile CountDownLatch writeStarted;
        volatile CountDownLatch allowWrite;

        void blockNextWrite() {
            writeStarted = new CountDownLatch(1);
            allowWrite = new CountDownLatch(1);
        }

        TestFilePersistence(File file) {
            this.file = file;
        }

        @Override
        public byte[] read() throws IOException {
            File backup = new File(file.getPath() + ".bak");
            if (!file.exists() && !backup.exists()) {
                return null;
            }
            try (FileInputStream input = new AtomicFile(file).openRead();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
                return output.toByteArray();
            }
        }

        @Override
        public synchronized boolean write(byte[] bytes) {
            CountDownLatch started = writeStarted;
            CountDownLatch release = allowWrite;
            if (started != null && release != null) {
                writeStarted = null;
                allowWrite = null;
                started.countDown();
                try {
                    if (!release.await(2, TimeUnit.SECONDS)) {
                        return false;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }

            AtomicFile atomicFile = new AtomicFile(file);
            FileOutputStream output = null;
            try {
                File parent = file.getAbsoluteFile().getParentFile();
                if (parent != null && !parent.exists()
                        && !parent.mkdirs() && !parent.isDirectory()) {
                    return false;
                }
                output = atomicFile.startWrite();
                if (failNextWrite) {
                    failNextWrite = false;
                    output.write(new byte[]{1, 2, 3});
                    atomicFile.failWrite(output);
                    output = null;
                    return false;
                }
                output.write(bytes);
                output.flush();
                atomicFile.finishWrite(output);
                output = null;
                return true;
            } catch (IOException e) {
                if (output != null) {
                    atomicFile.failWrite(output);
                }
                return false;
            }
        }
    }

    private static final class QueuePoster implements BLocationManagerService.CallbackPoster {
        private final LinkedBlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();

        @Override
        public void post(Runnable callback) {
            callbacks.add(callback);
        }

        Runnable awaitNext(long timeout, TimeUnit unit) throws InterruptedException {
            return callbacks.poll(timeout, unit);
        }
    }
}
