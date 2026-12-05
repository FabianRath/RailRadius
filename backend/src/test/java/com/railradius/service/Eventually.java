package com.railradius.service;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/** What another thread does shows up a little later: polls until a condition holds or the timeout is over. */
final class Eventually {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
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
}
