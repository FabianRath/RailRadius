package com.railradius.service;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** What another thread does shows up a little later: polls until a condition holds or the timeout is over. */
final class Eventually {

    static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final long POLL_MS = 10;

    private Eventually() {
    }

    static boolean eventually(BooleanSupplier condition) throws InterruptedException {
        long endNanos = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > endNanos) return false;
            Thread.sleep(POLL_MS);
        }
        return true;
    }

    /** For a lambda that may not throw: waits until another thread counts the latch down. */
    static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /** What another thread's task returns, waited for no longer than the timeout. */
    static <T> T resultOf(Future<T> task) throws InterruptedException, ExecutionException, TimeoutException {
        return task.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    }
}
