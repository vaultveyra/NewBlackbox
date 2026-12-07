package top.niunaijun.blackbox.core.system.location;

import android.os.IBinder;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class LocationRecord {
    public final String packageName;
    public final int userId;
    final IBinder listener;

    private final AtomicBoolean mCancelled = new AtomicBoolean(false);
    private final AtomicInteger mLoopIterations = new AtomicInteger(0);
    private final CountDownLatch mFinished = new CountDownLatch(1);
    volatile IBinder.DeathRecipient deathRecipient;
    private volatile FutureTask<Void> mWorkerTask;

    public LocationRecord(IBinder listener, String packageName, int userId) {
        if (listener == null || packageName == null || packageName.isEmpty() || userId < 0) {
            throw new IllegalArgumentException("Invalid location listener identity");
        }
        this.listener = listener;
        this.packageName = packageName;
        this.userId = userId;
    }

    FutureTask<Void> createWorkerTask(Callable<Void> worker) {
        FutureTask<Void> task = new FutureTask<Void>(worker) {
            private final AtomicBoolean mRunEntered = new AtomicBoolean(false);

            @Override
            public void run() {
                mRunEntered.set(true);
                try {
                    super.run();
                } finally {
                    mFinished.countDown();
                }
            }

            @Override
            protected void done() {
                // cancel() before the executor starts the task must not leave
                // deletion waiting forever for a worker that will never run.
                if (!mRunEntered.get()) {
                    mFinished.countDown();
                }
            }
        };
        mWorkerTask = task;
        return task;
    }

    public boolean isCancelled() {
        return mCancelled.get();
    }

    void markCancelled() {
        mCancelled.set(true);
    }

    void cancelWorker() {
        mCancelled.set(true);
        FutureTask<Void> task = mWorkerTask;
        if (task == null) {
            mFinished.countDown();
        } else {
            task.cancel(true);
        }
    }

    void incrementLoopIterations() {
        mLoopIterations.incrementAndGet();
    }

    public int getLoopIterations() {
        return mLoopIterations.get();
    }

    boolean awaitFinished(long timeout, TimeUnit unit) {
        try {
            return mFinished.await(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
