package com.railradius.service;

import com.railradius.dto.FoundStations;
import com.railradius.dto.ReachableStation;
import com.railradius.dto.ReachableStationSummary;
import com.railradius.dto.SearchError;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

/** Answers reachability requests: validates them, has the search admitted ({@link SearchAdmission}), maps results. */
@Service
@Slf4j
public class ReachabilityService {

    private static final String OUT_OF_MEMORY_MESSAGE = "The server is too busy for this search, please try again later";
    // An unexpected exception's text is internal detail, so the client gets this instead (B43)
    private static final String INTERNAL_ERROR_MESSAGE = "Something went wrong on the server, please try again later";
    // The error event's reason for a failure that is no refusal
    private static final String FAILED_REASON = "FAILED";
    private static final String PAGE_OUTDATED_REASON = "PAGE_OUTDATED";
    private static final String PAGE_OUTDATED_MESSAGE = "RailRadius was updated. Please reload the page. / "
            + "RailRadius wurde aktualisiert. Bitte lade die Seite neu.";

    private final ReachabilityCache cache;
    private final SearchAdmission admission;
    private final ReachabilityWarmer warmer;
    private final JourneyLegBuilder legBuilder;
    private final TrackLines trackLines;
    private final SearchRequestValidator validator;
    private final TransitGraph graph;
    private final UsageCounts usageCounts;
    private final Executor roundSender;

    @Value("${railradius.cache.predictive-enabled:true}")
    private boolean predictiveEnabled;

    // With @EnableScheduling the task scheduler is an Executor too; rounds are sent on the task executor
    public ReachabilityService(ReachabilityCache cache, SearchAdmission admission, ReachabilityWarmer warmer,
                               JourneyLegBuilder legBuilder, TrackLines trackLines, SearchRequestValidator validator,
                               TransitGraph graph, UsageCounts usageCounts,
                               @Qualifier("applicationTaskExecutor") Executor roundSender) {
        this.cache = cache;
        this.admission = admission;
        this.warmer = warmer;
        this.legBuilder = legBuilder;
        this.trackLines = trackLines;
        this.validator = validator;
        this.graph = graph;
        this.usageCounts = usageCounts;
        this.roundSender = roundSender;
    }

    /**
     * The journey to targetId with the path the stream sent for it; empty if the target is not reachable within the
     * request's limits. The search result is usually stored by the stream that showed the station.
     *
     * @throws SearchRefusal if the request is invalid or the search is refused ({@link SearchAdmission#admit})
     */
    public Optional<ReachableStation> journey(SearchAdmission.Client client, SearchRequest request, String targetId) {
        SearchOptions search = validator.validate(request);
        if (targetId.equals(search.startId())) return Optional.empty();
        CompactResult result = admission.admit(client, search, SearchAdmission.SearchListener.NONE);
        boolean timed = search.mode().hasTimes();
        return result.paths(targetId).stream().findFirst()
                .flatMap(path -> timed ? legBuilder.toReachableStation(result, targetId, path.transfers())
                        : legBuilder.toNetworkStation(result, targetId, path.transfers()))
                .map(station -> trackLines.addTo(station, result.served()::station));
    }

    /**
     * Resolves the request and sends the stations to the emitter in batches, then a "done" event. A search sends
     * each round's stations when the round ends, on another thread while the next round runs; a stored result is sent
     * at once. Runs on a worker thread; the HTTP
     * response stays open until it completes. A search that waits for a {@link SearchGate} permit sends SSE comments
     * meanwhile. The search never waits for a send, so a client that stops reading can't hold its permit; once a send
     * has failed because the client is gone, it stops at the next round, which frees its permit. A refused
     * search ({@link SearchRefusal}) gets an error event with the refusal's reason instead.
     *
     * @param labelledRegion the region whose {@link StationLabels} the client has, so its stations go out by ID only;
     *                       null if it has none of the start's region
     */
    public void calculateReachabilityStreaming(SearchAdmission.Client client, SearchRequest request,
                                               String labelledRegion, SseEmitter emitter) {
        long startMs = System.currentTimeMillis();
        try {
            SearchOptions search = validator.validate(request);
            usageCounts.countServerSearch(search);
            StreamedStations streamed = new StreamedStations(search, labelledRegion, emitter, startMs);
            streamed.sendNew(streamed.search(client));
            log.info("Streamed {} stations in {} ms, the first after {} ms", streamed.shown.count(),
                    System.currentTimeMillis() - startMs, streamed.firstSentMs);
            streamed.sendDone();
            emitter.complete();

            if (predictiveEnabled) {
                warmer.warmHigherTransferCounts(client, search);
            }
        } catch (CancellationException e) {
            log.info("Stream stopped after {} ms: {}", System.currentTimeMillis() - startMs, e.getMessage());
            emitter.complete();
        } catch (SearchRefusal e) {
            sendError(emitter, e.toSearchError());
        } catch (Exception e) {
            log.error("Search from {} x{} failed", request.startId(), request.maxTransfers(), e);
            sendError(emitter, searchError(FAILED_REASON, INTERNAL_ERROR_MESSAGE));
        } catch (OutOfMemoryError e) {
            // The failed search's memory is garbage once it has unwound, and its permit is free, so the app goes on;
            // without this the client would wait for an event forever (B38)
            log.error("Search from {} x{} ran out of memory", request.startId(), request.maxTransfers(),
                    e);
            sendError(emitter, searchError(SearchRefusal.Reason.BUSY.name(), OUT_OF_MEMORY_MESSAGE));
        }
    }

    /**
     * For a page from before the stream's format changed, open since then: that page shows the message of an error it
     * doesn't know. Goes one release after 2026-12.
     */
    public void refuseOutdatedPage(SseEmitter emitter) {
        sendError(emitter, searchError(PAGE_OUTDATED_REASON, PAGE_OUTDATED_MESSAGE));
    }

    // Ends the stream normally: the error event is the client's answer and the caller has logged what it needs.
    // completeWithError would hand the exception to Spring after the response is committed, which logs it as a
    // server error (B39)
    private static void sendError(SseEmitter emitter, SearchError error) {
        try {
            emitter.send(SseEmitter.event().name("error").data(error));
        } catch (Exception sendError) {
            log.debug("Could not send the error event, the client is gone", sendError);
        }
        emitter.complete();
    }

    private static SearchError searchError(String reason, String message) {
        return SearchError.builder().reason(reason).message(message).build();
    }

    public Map<String, Object> getCacheStats() {
        List<String> warming = warmer.getWarmingInProgress();
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("warmingInProgress", warming);
        stats.put("warmingCount", warming.size());
        stats.putAll(cache.getStats());
        return stats;
    }

    /** Sends the stations a search shows ({@link ShownStations}) as they come. */
    private final class StreamedStations implements SearchAdmission.SearchListener {

        private final SearchOptions options;
        private final ShownStations shown;
        private final String labelledRegion;
        private final SseEmitter emitter;
        private final long startMs;
        private long firstSentMs = -1;
        // The rounds being built and sent on roundSender, one after the other, so the search goes on meanwhile (#84)
        private CompletableFuture<Void> sending = CompletableFuture.completedFuture(null);

        StreamedStations(SearchOptions options, String labelledRegion, SseEmitter emitter, long startMs) {
            this.options = options;
            this.shown = new ShownStations(options.startId(), legBuilder, options.mode());
            this.labelledRegion = labelledRegion;
            this.emitter = emitter;
            this.startMs = startMs;
        }

        @Override
        public void queued() {
            send(SseEmitter.event().comment("queued"));
        }

        // Rounds still being sent when the search ends are let finish first, with its permit already free, so an error
        // event comes last
        CompactResult search(SearchAdmission.Client client) {
            try {
                return admission.admit(client, options, this);
            } finally {
                sending.exceptionally(sendFailure -> null).join();
            }
        }

        @Override
        public void roundPaths(Map<String, CompactResult.PathSummary> paths) {
            // No result yet to name the graph: a station missing from the one served now is sent with the result
            ServedGraph served = graph.served();
            // A gone client stops the search once a send has failed. A send still running is not waited for: a client
            // that stops reading would hold the permit until its socket write times out (GHSA-9rg5-w5wc-3q94). The
            // rounds queue behind it in order
            if (sending.isCompletedExceptionally()) awaitSending();
            sending = sending.thenRunAsync(() -> sendBatches(served, shown.newInRound(served, paths)), roundSender);
        }

        /**
         * Sends the stations not sent yet, as summaries: a station's journey is fetched when it is clicked
         * ({@link #journey}).
         */
        void sendNew(CompactResult result) {
            awaitSending();
            sendBatches(result.served(), shown.newInResult(result));
        }

        void sendDone() {
            send(SseEmitter.event().name("done").data(Map.of(
                    "total", shown.count(),
                    "calculationTimeMs", System.currentTimeMillis() - startMs)));
        }

        private void sendBatches(ServedGraph served, List<ReachableStationSummary> stations) {
            if (!stations.isEmpty() && firstSentMs < 0) firstSentMs = System.currentTimeMillis() - startMs;
            for (FoundStations batch : StationBatches.of(served, labelledRegion, stations)) {
                send(SseEmitter.event().name("stations").data(batch));
            }
        }

        // Waits for the rounds' sends and throws what failed one of them, as if the search thread had sent it
        private void awaitSending() {
            try {
                sending.join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException failure) throw failure;
                if (e.getCause() instanceof Error failure) throw failure;
                throw e;
            }
        }

        // A failed send means the client is gone: stop instead of searching for nobody
        private void send(SseEmitter.SseEventBuilder event) {
            try {
                emitter.send(event);
            } catch (IOException | IllegalStateException e) {
                CancellationException gone = new CancellationException("the client is gone");
                gone.initCause(e);
                throw gone;
            }
        }
    }
}
