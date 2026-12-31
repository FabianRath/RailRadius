package com.railradius.service;

import com.railradius.dto.FoundStations;
import com.railradius.dto.ReachableStation;
import com.railradius.dto.ReachableStationSummary;
import com.railradius.dto.SearchError;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.railradius.service.Eventually.TIMEOUT;
import static com.railradius.service.Eventually.awaitQuietly;
import static com.railradius.service.Eventually.eventually;
import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static com.railradius.service.GtfsTestFixtures.WARM_CLIENT_INTERVAL_SECONDS;
import static com.railradius.service.GtfsTestFixtures.liveOptions;
import static com.railradius.service.GtfsTestFixtures.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/** The SSE stream of a search, and what turns a search away: budget, queue, deadline and failures. */
class ReachabilityStreamTest {

    // What SearchRateLimiter charges over the 4 weeks for 10 transfers at the 360-min max wait
    private static final int BIG_SEARCH_COST = 36;
    private static final int SERVICE_UNAVAILABLE = 503;

    @TempDir
    static Path tempDir;

    static TransitGraph gtfs;

    @BeforeAll
    static void loadFixture() throws Exception {
        gtfs = GtfsTestFixtures.load(tempDir, "alpha", "beta");
    }

    // B41, B42: a request outside the API's bounds costs no budget, searches nothing and stores nothing
    @Test
    void invalidRequestsAreRejectedBeforeTheyAreChargedOrStored() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceWithBudgetForOneBigSearch(cache);
        List<SearchRequest> invalid = List.of(
                request("alpha:A1", -1, 0, 180, null),
                request("alpha:A1", 11, 0, 180, null),
                request("alpha:A1", 1, -1, 180, null),
                request("alpha:A1", 1, 0, 361, null),
                request("alpha:A1", 1, 30, 20, null),
                request("alpha:A1", 1, 0, 180, Double.NaN),
                request("alpha:A1", 1, 0, 180, 0.0),
                request("alpha:A1", 1, 0, 180, 25.0),
                request("alpha:NOPE", 1, 0, 180, null),
                request(null, 1, 0, 180, null));

        for (SearchRequest request : invalid) {
            RecordingEmitter emitter = stream(service, request);

            assertThat(emitter.texts).as("%s", request).anyMatch(text -> text.contains("event:error"));
            assertThat(emitter.completed).isTrue();
            assertThatThrownBy(() -> service.journey(VISITOR, request, "alpha:A2"))
                    .isInstanceOf(SearchRefusal.class);
        }
        assertThat(cache.getStats()).containsEntry("rawPathCacheEntries", 0L);
        RecordingEmitter fullBudget = stream(service, streamRequest("alpha:A1", 5));
        assertThat(fullBudget.done().get("total")).isEqualTo(fullBudget.streamedStopIds().size());
    }

    @Test
    void aSearchOverTheBudgetIsNotCountedAsASearch(@TempDir Path dir) {
        UsageCounts counts = GtfsTestFixtures.usageCounts(gtfs, GtfsTestFixtures.unlimitedRateLimiter(),
                dir.resolve("usage-counts.json").toString());
        SearchAdmission admission = GtfsTestFixtures.admission(gtfs, GtfsTestFixtures.reachabilityCache(gtfs),
                GtfsTestFixtures.gate(1, 1), new SearchRateLimiter(BIG_SEARCH_COST, 1, () -> 0L),
                NativeReachabilitySearch.NO_DEADLINE);
        ReachabilityService service = new ReachabilityService(admission,
                new ReachabilityWarmer(null, admission, false, 0, WARM_CLIENT_INTERVAL_SECONDS,
                        new SimpleMeterRegistry()),
                new JourneyLegBuilder(), GtfsTestFixtures.NO_TRACK_LINES, new SearchRequestValidator(gtfs), gtfs,
                counts, GtfsTestFixtures.noMapNames(gtfs), Runnable::run);
        stream(service, request("alpha:A1", 10, 0, SearchOptions.MAX_TRANSFER_WAIT_MINUTES, null));

        RecordingEmitter refused = stream(service, streamRequest("alpha:A2", 5));

        assertThat(refused.texts).anyMatch(text -> text.contains("event:error"));
        assertThat(counts.perDay()).extracting(UsageCounts.DayUsage::serverSearches).containsExactly(1L);
    }

    @Test
    void doneEventCountsOnlyStationsWithinMaxJourneyTime() {
        // A2 (30 min) and A3/B1 (60 min) fit into 1 h, B2 (120 min) does not
        ReachabilityService service = GtfsTestFixtures.reachabilityService(gtfs);
        RecordingEmitter emitter = stream(service, request("alpha:A1", 1, 0, 180, 1.0));

        assertThat(emitter.streamedStations()).hasSize(2);
        assertThat(emitter.done().get("total")).isEqualTo(2);
    }

    @Test
    void uncachedStreamSendsEachStationOnceAndMatchesTheCachedRepeat() {
        ReachabilityService service = GtfsTestFixtures.reachabilityService(gtfs);
        SearchRequest request = request("alpha:A1", 1, 0, 180, null);

        RecordingEmitter first = stream(service, request);
        RecordingEmitter repeat = stream(service, request);

        assertThat(first.streamedStopIds()).doesNotHaveDuplicates().doesNotContain("alpha:A1");
        assertThat(first.streamedStopIds()).containsExactlyInAnyOrderElementsOf(repeat.streamedStopIds());
        assertThat(first.done().get("total")).isEqualTo(first.streamedStopIds().size());
        assertThat(repeat.done().get("total")).isEqualTo(repeat.streamedStopIds().size());
    }

    // B4 while streaming by round: E6 is first reached in round 1, but only round 2 brings it within the time limit
    @Test
    void streamWithATimeLimitSendsTheStationsThatHaveAJourney(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "epsilon");
        ReachabilityService service = GtfsTestFixtures.reachabilityService(graph);
        SearchRequest request = request("epsilon:E1", 2, 0, SearchOptions.MAX_TRANSFER_WAIT_MINUTES, 2.0);

        RecordingEmitter emitter = stream(service, request);
        List<ReachableStation> expected = graph.getAllStations().keySet().stream()
                .flatMap(stopId -> service.journey(VISITOR, request, stopId).stream())
                .toList();

        assertThat(emitter.streamedStations())
                .extracting(ReachableStationSummary::getStopId, ReachableStationSummary::getTransfers,
                        ReachableStationSummary::getTotalDurationMinutes)
                .containsExactlyInAnyOrderElementsOf(expected.stream()
                        .map(station -> tuple(station.getStopId(), station.getTransfers(),
                                station.getTotalDurationMinutes()))
                        .toList());
        assertThat(emitter.streamedStopIds()).contains("epsilon:E6");
    }

    // Rounds are sent off the search thread (#84), still one after the other, and the done event after all of them
    @Test
    void streamSendsTheRoundsInOrderAndTheDoneEventLast(@TempDir Path dir) throws Exception {
        TransitGraph graph = GtfsTestFixtures.load(dir, "epsilon");
        RecordingEmitter emitter = stream(GtfsTestFixtures.reachabilityService(graph),
                request("epsilon:E1", 2, 0, SearchOptions.MAX_TRANSFER_WAIT_MINUTES, null));

        assertThat(emitter.streamedStations()).extracting(ReachableStationSummary::getTransfers)
                .isSorted().contains(0, 1, 2);
        assertThat(emitter.texts.getLast()).contains("event:done");
    }

    @Test
    void aPageFromBeforeTheShortFormatIsAskedToReload() {
        RecordingEmitter emitter = new RecordingEmitter();

        GtfsTestFixtures.reachabilityService(gtfs).refuseOutdatedPage(emitter);

        assertThat(emitter.searchError().getReason()).isEqualTo("PAGE_OUTDATED");
        assertThat(emitter.searchError().getMessage()).contains("reload the page", "lade die Seite neu");
        assertThat(emitter.completed).isTrue();
    }

    @Test
    void streamStopsSearchingWhenTheClientIsGone() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceSendingOnTheSearchThread(cache, GtfsTestFixtures.gate(1, 0));
        GoneClientEmitter emitter = new GoneClientEmitter("event:stations");

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, null, emitter);

        assertThat(emitter.sendAttempts).isEqualTo(1);
        assertThat(cache.contains(liveOptions("alpha:A1", 3))).isFalse();
    }

    @Test
    void clientGoneBeforeTheDoneEventEndsTheStreamWithoutAnErrorEvent() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = GtfsTestFixtures.reachabilityService(gtfs, cache);
        // Spring's send after a timeout or a gone client fails like this
        RecordingEmitter emitter = new RecordingEmitter() {
            @Override
            public void send(SseEventBuilder event) {
                if (sends(event, "event:done")) {
                    throw new IllegalStateException("ResponseBodyEmitter has already completed");
                }
                super.send(event);
            }
        };

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, null, emitter);

        assertThat(emitter.texts).noneMatch(text -> text.contains("event:error"));
        assertThat(emitter.completed).isTrue();
        assertThat(cache.contains(liveOptions("alpha:A1", 3))).isTrue();
    }

    @Test
    void streamThatTimedOutStopsSearchingAndFreesItsPermit() {
        SearchGate gate = GtfsTestFixtures.gate(1, 0);
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceSendingOnTheSearchThread(cache, gate);
        // Spring's timeout marks the emitter complete just like this, so every later send fails
        SseEmitter emitter = new SseEmitter();
        emitter.complete();

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, null, emitter);

        assertThat(cache.contains(liveOptions("alpha:A1", 3))).isFalse();
        assertThat(gate.runIfFree(() -> true)).isPresent();
    }

    @Test
    void clientThatStopsReadingDoesNotKeepTheSearchFromFinishingAndFreeingItsPermit() throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 0);
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceWithGate(cache, gate, NativeReachabilitySearch.NO_DEADLINE);
        StalledClientEmitter emitter = new StalledClientEmitter();

        Thread stream = Thread.ofVirtual().start(
                () -> service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, null, emitter));
        try {
            assertThat(emitter.firstSendWaits.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            // While the first round's send still waits (GHSA-9rg5-w5wc-3q94)
            assertThat(eventually(() -> cache.contains(liveOptions("alpha:A1", 3))))
                    .isTrue();
            assertThat(eventually(() -> gate.runIfFree(() -> true).isPresent())).isTrue();
        } finally {
            emitter.reading.countDown();
        }
        assertThat(stream.join(TIMEOUT)).isTrue();
        RecordingEmitter repeat = stream(service, streamRequest("alpha:A1", 3));
        assertThat(emitter.streamedStations()).extracting(ReachableStationSummary::getTransfers).isSorted();
        assertThat(emitter.streamedStopIds()).containsExactlyInAnyOrderElementsOf(repeat.streamedStopIds());
        assertThat(emitter.done().get("total")).isEqualTo(emitter.streamedStopIds().size());
    }

    // Only a send finds out that a waiting stream's page is closed, so it must not wait silently for its permit
    @Test
    void queuedStreamOfAGoneClientEndsWhileItStillWaits() throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 1);
        ReachabilityService service = serviceWithGate(GtfsTestFixtures.reachabilityCache(gtfs), gate,
                NativeReachabilitySearch.NO_DEADLINE);
        GoneClientEmitter emitter = new GoneClientEmitter(":queued");

        try (HeldPermit _ = new HeldPermit(gate)) {
            Thread stream = Thread.ofVirtual().start(() -> service.calculateReachabilityStreaming(VISITOR,
                    streamRequest("alpha:A1", 1), null, null, emitter));
            assertThat(stream.join(TIMEOUT)).isTrue();
        }
    }

    @Test
    void streamWarmsTheHigherTransferCountsOnlyOnceASuccessfulStreamIsComplete() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        SearchAdmission admission = GtfsTestFixtures.admission(gtfs, cache);
        RecordingEmitter succeeding = new RecordingEmitter();
        List<Boolean> completedWhenWarmed = new ArrayList<>();
        ReachabilityWarmer warmer = new ReachabilityWarmer(cache, admission, true, 3, WARM_CLIENT_INTERVAL_SECONDS,
                new SimpleMeterRegistry()) {
            @Override
            void warmHigherTransferCounts(SearchAdmission.Client client, SearchOptions queried) {
                completedWhenWarmed.add(succeeding.completed);
                super.warmHigherTransferCounts(client, queried);
            }
        };
        ReachabilityService service = GtfsTestFixtures.reachabilityService(gtfs, admission, warmer, Runnable::run);
        FailingStationsEmitter failing = new FailingStationsEmitter(() -> {
            throw new IllegalArgumentException("No stations for this one");
        });

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 1), null, null, failing);
        assertThat(completedWhenWarmed).isEmpty();
        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 1), null, null, succeeding);

        assertThat(completedWhenWarmed).containsExactly(true);
        assertThat(cache.contains(liveOptions("alpha:A1", 3))).isTrue();
    }

    @Test
    void streamTurnedAwayWhenTheSearchQueueIsFullEndsWithAnErrorEvent() throws Exception {
        SearchGate gate = GtfsTestFixtures.gate(1, 0);
        ReachabilityService service = serviceWithGate(GtfsTestFixtures.reachabilityCache(gtfs), gate,
                NativeReachabilitySearch.NO_DEADLINE);
        RecordingEmitter emitter = new RecordingEmitter();

        try (HeldPermit _ = new HeldPermit(gate)) {
            service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 1), null, null, emitter);
        }

        assertEndedWithErrorEvent(emitter);
        assertThat(emitter.streamedStations()).isEmpty();
    }

    @Test
    void streamOverTheSearchBudgetEndsWithAnErrorEventAndSearchesNothing() {
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceWithBudgetForOneBigSearch(cache);
        stream(service, request("alpha:A1", 10, 0, 360, null));

        RecordingEmitter emitter = stream(service, streamRequest("alpha:A2", 0));

        assertThat(emitter.searchError()).extracting(SearchError::getReason).isEqualTo("TOO_MANY_SEARCHES");
        assertThat(emitter.searchError().getWaitSeconds()).isPositive();
        assertThat(emitter.completed).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(cache.contains(liveOptions("alpha:A2", 0))).isFalse();
    }

    @Test
    void adminSearchesAreNeverRateLimited() {
        ReachabilityService service = serviceWithBudgetForOneBigSearch(GtfsTestFixtures.reachabilityCache(gtfs));
        SearchAdmission.Client admin = new SearchAdmission.Client(VISITOR.ip(), true);
        SearchRequest big = request("alpha:A1", 10, 0, 360, null);
        // Empties the budget
        stream(service, big);

        RecordingEmitter searched = new RecordingEmitter();
        service.calculateReachabilityStreaming(admin, streamRequest("alpha:A2", 0), null, null, searched);
        RecordingEmitter stored = new RecordingEmitter();
        service.calculateReachabilityStreaming(admin, big, null, null, stored);

        assertThat(searched.done().get("total")).isEqualTo(searched.streamedStopIds().size());
        assertThat(stored.done().get("total")).isEqualTo(stored.streamedStopIds().size());
    }

    @Test
    void streamThatRunsOutOfMemorySendsAnErrorAndFreesItsPermit() {
        ReachabilityService service = serviceWithGate(GtfsTestFixtures.reachabilityCache(gtfs),
                GtfsTestFixtures.gate(1, 0), NativeReachabilitySearch.NO_DEADLINE);
        FailingStationsEmitter emitter = new FailingStationsEmitter(() -> {
            throw new OutOfMemoryError("Java heap space");
        });

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 3), null, null, emitter);

        assertEndedWithErrorEvent(emitter);
        RecordingEmitter next = stream(service, streamRequest("alpha:A1", 3));
        assertThat(next.error).isNull();
        assertThat(next.done().get("total")).isEqualTo(next.streamedStopIds().size());
    }

    @Test
    void streamPastTheSearchDeadlineSendsAnErrorStoresNothingAndFreesItsPermit() {
        SearchGate gate = GtfsTestFixtures.gate(1, 0);
        ReachabilityCache cache = GtfsTestFixtures.reachabilityCache(gtfs);
        ReachabilityService service = serviceWithGate(cache, gate, Duration.ZERO);
        RecordingEmitter emitter = stream(service, streamRequest("alpha:A1", 3));

        assertThat(emitter.searchError()).extracting(SearchError::getReason, SearchError::getWaitSeconds)
                .containsExactly("TOO_SLOW", null);
        assertThat(emitter.completed).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(cache.contains(liveOptions("alpha:A1", 3))).isFalse();
        assertThat(gate.runIfFree(() -> true)).isPresent();
    }

    @Test
    void journeyPastTheSearchDeadlineIsRefusedAndFreesItsPermit() {
        SearchGate gate = GtfsTestFixtures.gate(1, 0);
        ReachabilityService service = serviceWithGate(GtfsTestFixtures.reachabilityCache(gtfs), gate, Duration.ZERO);

        assertThatThrownBy(() -> service.journey(VISITOR, streamRequest("alpha:A1", 3), "beta:B2"))
                .isInstanceOfSatisfying(SearchRefusal.class, refusal -> assertThat(refusal.getStatusCode().value())
                        .isEqualTo(SERVICE_UNAVAILABLE));
        assertThat(gate.runIfFree(() -> true)).isPresent();
    }

    @Test
    void streamThatFailsUnexpectedlySendsAGenericErrorWithoutTheExceptionText() {
        ReachabilityService service = GtfsTestFixtures.reachabilityService(gtfs);
        // Not an IllegalStateException: from a send, that means the client is gone
        FailingStationsEmitter emitter = new FailingStationsEmitter(() -> {
            throw new IllegalArgumentException("Journey too long for the search: -36 minutes");
        });

        service.calculateReachabilityStreaming(VISITOR, streamRequest("alpha:A1", 1), null, null, emitter);

        assertEndedWithErrorEvent(emitter);
        assertThat(emitter.texts).noneMatch(text -> text.contains("-36 minutes"));
    }

    private static RecordingEmitter stream(ReachabilityService service, SearchRequest request) {
        RecordingEmitter emitter = new RecordingEmitter();
        service.calculateReachabilityStreaming(VISITOR, request, null, null, emitter);
        return emitter;
    }

    private static void assertEndedWithErrorEvent(RecordingEmitter emitter) {
        assertThat(emitter.texts).anyMatch(text -> text.contains("event:error"));
        assertThat(emitter.completed).isTrue();
        // completeWithError would hand the exception to Spring after the response is committed and log it (B39)
        assertThat(emitter.error).isNull();
    }

    /** Captures every sent SSE event and how the stream ended instead of writing them to a response. */
    private static class RecordingEmitter extends SseEmitter {
        final List<Object> payloads = new ArrayList<>();
        final List<String> texts = new ArrayList<>();
        boolean completed;
        Throwable error;

        @Override
        public void send(SseEventBuilder event) {
            List<Object> data = event.build().stream().map(DataWithMediaType::getData).toList();
            data.stream().filter(item -> !(item instanceof String)).forEach(payloads::add);
            texts.add(text(data));
        }

        @Override
        public void complete() {
            completed = true;
        }

        @Override
        public void completeWithError(Throwable ex) {
            error = ex;
        }

        List<ReachableStationSummary> streamedStations() {
            return payloads.stream()
                    .filter(FoundStations.class::isInstance).map(FoundStations.class::cast)
                    .flatMap(found -> found.getOthers().stream())
                    .toList();
        }

        List<String> streamedStopIds() {
            return streamedStations().stream().map(ReachableStationSummary::getStopId).toList();
        }

        SearchError searchError() {
            return payloads.stream()
                    .filter(SearchError.class::isInstance).map(SearchError.class::cast)
                    .findFirst().orElseThrow();
        }

        Map<?, ?> done() {
            return payloads.stream()
                    .filter(Map.class::isInstance).map(Map.class::cast)
                    .findFirst().orElseThrow();
        }
    }

    /** Sending the first stations runs failure, which throws as a failing search would. */
    private static class FailingStationsEmitter extends RecordingEmitter {
        private final Runnable failure;

        FailingStationsEmitter(Runnable failure) {
            this.failure = failure;
        }

        @Override
        public void send(SseEventBuilder event) {
            if (sends(event, "event:stations")) failure.run();
            super.send(event);
        }
    }

    private static boolean sends(SseEmitter.SseEventBuilder event, String eventLine) {
        return text(event.build().stream().map(ResponseBodyEmitter.DataWithMediaType::getData).toList())
                .contains(eventLine);
    }

    // The SSE framing of an event: its name, id and comment lines, without the data objects
    private static String text(List<Object> eventData) {
        return eventData.stream().filter(String.class::isInstance).map(String.class::cast)
                .collect(Collectors.joining());
    }

    /** A client that closed the page while its search ran or waited: sending it the event of this line fails. */
    private static class GoneClientEmitter extends SseEmitter {
        private final String failingLine;
        int sendAttempts;

        GoneClientEmitter(String failingLine) {
            this.failingLine = failingLine;
        }

        @Override
        public void send(SseEventBuilder event) throws IOException {
            if (!sends(event, failingLine)) return;
            sendAttempts++;
            throw new IOException("Broken pipe");
        }
    }

    /** A client that stops reading: sending it stations waits, as a write to its full socket would, until it reads. */
    private static class StalledClientEmitter extends RecordingEmitter {
        final CountDownLatch firstSendWaits = new CountDownLatch(1);
        final CountDownLatch reading = new CountDownLatch(1);

        @Override
        public void send(SseEventBuilder event) {
            if (!sends(event, "event:stations")) {
                super.send(event);
                return;
            }
            firstSendWaits.countDown();
            awaitQuietly(reading);
            super.send(event);
        }
    }

    private static SearchRequest streamRequest(String start, int maxTransfers) {
        return request(start, maxTransfers, 0, 180, null);
    }

    // A clock that stands still, so the budget never refills during the test
    private ReachabilityService serviceWithBudgetForOneBigSearch(ReachabilityCache cache) {
        return GtfsTestFixtures.reachabilityService(gtfs, cache,
                new SearchRateLimiter(BIG_SEARCH_COST, 1, () -> 0L));
    }

    private static ReachabilityService serviceWithGate(ReachabilityCache cache, SearchGate gate, Duration deadline) {
        return GtfsTestFixtures.reachabilityService(gtfs, cache, GtfsTestFixtures.admission(gtfs, cache, gate,
                GtfsTestFixtures.unlimitedRateLimiter(), deadline));
    }

    // The search never waits for a send, so a failed one stops it only once the failure is known. Sent on the search
    // thread, it is known by the next round; in the app a fixture search's rounds would outrun the send
    private static ReachabilityService serviceSendingOnTheSearchThread(ReachabilityCache cache, SearchGate gate) {
        return GtfsTestFixtures.reachabilityService(gtfs, cache, GtfsTestFixtures.admission(gtfs, cache, gate,
                GtfsTestFixtures.unlimitedRateLimiter(), NativeReachabilitySearch.NO_DEADLINE), Runnable::run);
    }
}
