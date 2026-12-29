package com.railradius.service;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.railradius.service.Eventually.TIMEOUT;
import static com.railradius.service.Eventually.awaitQuietly;
import static org.assertj.core.api.Assertions.assertThat;

/** Takes one permit of a {@link SearchGate} on another thread, as a running search would, and frees it on close. */
final class HeldPermit implements AutoCloseable {

    private final CountDownLatch release = new CountDownLatch(1);
    private final Thread holder;

    HeldPermit(SearchGate gate) throws InterruptedException {
        CountDownLatch held = new CountDownLatch(1);
        holder = Thread.ofVirtual().start(() -> gate.run(() -> {
            held.countDown();
            awaitQuietly(release);
            return null;
        }, () -> {}));
        assertThat(held.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).as("permit taken").isTrue();
    }

    @Override
    public void close() throws InterruptedException {
        release.countDown();
        assertThat(holder.join(TIMEOUT)).as("permit freed").isTrue();
    }
}
