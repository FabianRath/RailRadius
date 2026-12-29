package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.railradius.service.Eventually.TIMEOUT;
import static com.railradius.service.Eventually.resultOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchGateTest {

    @Test
    void aSearchBeyondThePermitsWaitsUntilOneIsFree() throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 1);
        FutureTask<String> waiting;
        try (HeldPermit _ = new HeldPermit(gate)) {
            waiting = startQueued(gate);
            assertThat(waiting.isDone()).isFalse();
        }

        assertThat(resultOf(waiting)).isEqualTo("searched");
    }

    @Test
    void aSearchIsTurnedAwayWhenTheQueueIsFull() throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 1);
        AtomicBoolean searched = new AtomicBoolean();
        try (HeldPermit _ = new HeldPermit(gate)) {
            startQueued(gate);

            assertThatThrownBy(() -> gate.run(() -> searched.getAndSet(true), () -> {}))
                    .isInstanceOf(SearchRefusal.class);
        }
        assertThat(searched).isFalse();
    }

    @Test
    void aQueuedSearchThatGivesUpLeavesTheQueue() throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 1);
        FutureTask<String> waiting;
        try (HeldPermit _ = new HeldPermit(gate)) {
            assertThatThrownBy(() -> gate.run(() -> "searched", () -> {
                throw new CancellationException("the client is gone");
            })).isInstanceOf(CancellationException.class);

            waiting = startQueued(gate);
        }

        assertThat(resultOf(waiting)).isEqualTo("searched");
    }

    @Test
    void runIfFreeSkipsTheSearchWhileEveryPermitIsTaken() throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 1);
        try (HeldPermit _ = new HeldPermit(gate)) {
            assertThat(gate.runIfFree(() -> "searched")).isEmpty();
        }

        assertThat(gate.runIfFree(() -> "searched")).contains("searched");
    }

    /** Starts a search and returns once it waits in the gate's queue. */
    private static FutureTask<String> startQueued(SearchGate gate) throws InterruptedException {
        CountDownLatch queued = new CountDownLatch(1);
        FutureTask<String> task = new FutureTask<>(() -> gate.run(() -> "searched", queued::countDown));
        Thread.ofVirtual().start(task);
        assertThat(queued.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
        return task;
    }
}
