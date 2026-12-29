package com.railradius.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Scheduler;
import com.railradius.util.ClientKeys;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Searches the configured transfer count after a query with fewer. The cache answers every lower count from it, so
 * raising the changes up to there is instant. Warming only uses a free search permit and never queues, so it never
 * delays a visitor's search.
 * Warm searches are free, so they are kept rare (GHSA-q6rp-7p59-mv6h): one at a time, so a permit stays free for
 * visitors; at most one per client key ({@link ClientKeys#rateLimitKey}) per interval, so a client can't set off a
 * free 5-change search with every 1-token one; and only at the default wait at changes and the 4 weeks. The mode and
 * the journey limit are the query's.
 */
@Component
@Slf4j
public class ReachabilityWarmer {

    // The privacy policy (legal.html → Search limit) promises an IP address is gone at the latest this long after its
    // last search, and a client key holds the address (IPv6: its /64)
    private static final long MAX_CLIENT_INTERVAL_SECONDS = 200;

    private final ReachabilityCache cache;
    private final SearchAdmission admission;
    // Client keys that set off a warm search within the interval; the value is unused
    private final Cache<String, Boolean> recentClients;
    private final AtomicReference<SearchOptions> warming = new AtomicReference<>();
    private final MeterRegistry meters;
    private final boolean enabled;
    private final int maxWarmedTransfers;

    public ReachabilityWarmer(ReachabilityCache cache, SearchAdmission admission,
                              @Value("${railradius.cache.predictive-enabled:true}") boolean enabled,
                              @Value("${railradius.cache.predictive-max-transfers:5}") int maxWarmedTransfers,
                              @Value("${railradius.cache.predictive-client-interval-seconds:200}")
                              long clientIntervalSeconds, MeterRegistry meters) {
        if (clientIntervalSeconds > MAX_CLIENT_INTERVAL_SECONDS) {
            throw new IllegalArgumentException("cache.predictive-client-interval-seconds " + clientIntervalSeconds
                    + " is above " + MAX_CLIENT_INTERVAL_SECONDS
                    + ", the longest the privacy policy keeps an IP address");
        }
        this.cache = cache;
        this.admission = admission;
        this.meters = meters;
        this.enabled = enabled;
        this.maxWarmedTransfers = maxWarmedTransfers;
        // The scheduler drops a key on time, where Caffeine alone would wait for the next warm search to clean up
        this.recentClients = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(clientIntervalSeconds))
                .scheduler(Scheduler.systemScheduler())
                .build();
    }

    /** Runs on the caller's thread: the visitor's stream calls it once its response is complete. */
    void warmHigherTransferCounts(SearchAdmission.Client client, SearchOptions queried) {
        if (!enabled) return;
        SearchOptions key = queried.withMaxTransfers(maxWarmedTransfers);
        // The whole timetable's searches are rare and slow, so only the default horizon is warmed (#274)
        if (queried.maxTransfers() >= maxWarmedTransfers || !queried.hasDefaultWaits()
                || queried.horizon() != SearchHorizon.FOUR_WEEKS || cache.contains(key)) {
            return;
        }
        if (!warming.compareAndSet(null, key)) {
            log.debug("  Predictive cache: {} x{} skipped, another warm search runs",
                    key.startId(), key.maxTransfers());
            return;
        }
        try {
            if (recentClients.asMap().putIfAbsent(ClientKeys.rateLimitKey(client.ip()), Boolean.TRUE) != null) {
                log.debug("  Predictive cache: {} x{} skipped, its client warmed recently",
                        key.startId(), key.maxTransfers());
                return;
            }
            warm(key);
        } finally {
            warming.set(null);
        }
    }

    private void warm(SearchOptions key) {
        try {
            long startMs = System.currentTimeMillis();
            if (!admission.warmIfIdle(key)) {
                log.info("  Predictive cache: {} x{} skipped, no free search permit or an equal search runs",
                        key.startId(), key.maxTransfers());
                countRun("busy");
                return;
            }
            log.info("  Predictive cache warmed: {} x{} transfers in {}ms",
                    key.startId(), key.maxTransfers(), System.currentTimeMillis() - startMs);
            countRun("warmed");
        } catch (Exception | Error e) {
            // An Error too: it would else leave the stream's thread unlogged
            log.warn("  Predictive cache warming failed for {} x{}", key.startId(), key.maxTransfers(), e);
            countRun("failed");
        }
    }

    private void countRun(String outcome) {
        Counter.builder("railradius.warmer.runs").description("Warm searches tried, by outcome")
                .tag("outcome", outcome).register(meters).increment();
    }

    public List<String> getWarmingInProgress() {
        return Optional.ofNullable(warming.get()).map(SearchOptions::label).stream().toList();
    }

    /** What is being warmed and what the result cache holds, for the admin. */
    public Map<String, Object> getCacheStats() {
        List<String> inProgress = getWarmingInProgress();
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("warmingInProgress", inProgress);
        stats.put("warmingCount", inProgress.size());
        stats.putAll(cache.getStats());
        return stats;
    }
}
