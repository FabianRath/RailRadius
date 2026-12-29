package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.railradius.service.GtfsTestFixtures.liveOptions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InFlightSearchesTest {

    private static final Duration WAIT_CHECK = Duration.ofMillis(100);
    private static final SearchOptions KEY =
            liveOptions("alpha:A1", 1);

    // A dependent attached before the future completes runs on the completing thread inside the completion, so it sees
    // exactly what a waiter woken by it could see
    @Test
    void aFailedSearchIsTakenOutBeforeItsWaitersHearOfIt(@TempDir Path tempDir) throws Exception {
        CompactResult found = GtfsTestFixtures.liveResult(GtfsTestFixtures.load(tempDir, "alpha"), KEY.startId(), 1);
        InFlightSearches searches = new InFlightSearches(WAIT_CHECK, result -> true);
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch fail = new CountDownLatch(1);
        FutureTask<CompactResult> leader = new FutureTask<>(() -> searches.joinOrRun(KEY, () -> {
            running.countDown();
            awaitLatch(fail);
            throw new IllegalStateException("search failed");
        }, () -> {}));
        Thread.ofPlatform().daemon().start(leader);
        awaitLatch(running);
        Map<?, ?> listed = (Map<?, ?>) ReflectionTestUtils.getField(searches, "running");
        AtomicReference<Boolean> listedWhenTold = new AtomicReference<>();
        ((CompletableFuture<?>) listed.get(KEY))
                .whenComplete((result, failure) -> listedWhenTold.set(listed.containsKey(KEY)));

        fail.countDown();

        assertThatThrownBy(() -> leader.get(20, TimeUnit.SECONDS)).hasRootCauseMessage("search failed");
        assertThat(listedWhenTold.get()).isFalse();
        assertThat(searches.joinOrRun(KEY, () -> found, () -> {})).isSameAs(found);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(20, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
