package com.railradius.service;

import com.railradius.model.Station;
import com.railradius.service.SearchRequestValidator.ValidSearch;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * How often each start station was searched from, with which settings (#268), to tell which starts are worth
 * precomputing (#13). Totals only, with no IP address, time or session: nothing about who searched. Kept in
 * {@code file} across restarts like {@link UsageCounts}.
 */
@Slf4j
@Service
public class StartCounts {

    private static final ObjectMapper JSON = new ObjectMapper();
    // Every setting a report names is a new entry, so a script could otherwise fill the heap with made-up settings;
    // real searches, mostly at the form's defaults, stay far below this
    static final int MAX_STARTS = 100_000;

    private final TransitGraph graph;
    private final Path file;
    private final Map<Start, LongAdder> counts = new ConcurrentHashMap<>();

    /** A search's start and settings; maxJourneyMinutes null without a journey time limit. */
    record Start(String stationId, int maxTransfers, int minTransferMinutes, int maxTransferMinutes,
                 Integer maxJourneyMinutes) {}

    /** How often a start was searched from with these settings; the station's name is null if it is gone. */
    public record StartCount(String stationId, String stationName, int maxTransfers, int minTransferMinutes,
                             int maxTransferMinutes, Integer maxJourneyMinutes, long searches) {}

    public StartCounts(TransitGraph graph, @Value("${railradius.usage.start-file:data/start-counts.json}") String file) {
        this.graph = graph;
        this.file = Path.of(file).toAbsolutePath();
    }

    public void count(ValidSearch search) {
        add(startOf(search), 1);
    }

    /** Every start searched from, most searched first. */
    public List<StartCount> mostSearched() {
        return counts.entrySet().stream()
                .map(entry -> countOf(entry.getKey(), entry.getValue().sum()))
                .sorted(Comparator.comparingLong(StartCount::searches).reversed()
                        .thenComparing(StartCount::stationId))
                .toList();
    }

    @PostConstruct
    synchronized void load() {
        JsonFiles.readEach(JSON, file, StartCount[].class, saved -> add(new Start(saved.stationId(),
                saved.maxTransfers(), saved.minTransferMinutes(), saved.maxTransferMinutes(),
                saved.maxJourneyMinutes()), saved.searches()));
    }

    @Scheduled(fixedDelayString = "${railradius.usage.save-interval:PT5M}",
            initialDelayString = "${railradius.usage.save-interval:PT5M}")
    @PreDestroy
    synchronized void save() {
        if (counts.isEmpty()) return;
        try {
            JsonFiles.write(JSON.writer(), mostSearched(), file);
        } catch (IOException e) {
            log.warn("Start counts not saved to {}", file, e);
        }
    }

    private void add(Start start, long searches) {
        LongAdder count = counts.get(start);
        if (count == null) {
            if (counts.size() >= MAX_STARTS) return;
            count = counts.computeIfAbsent(start, key -> new LongAdder());
        }
        count.add(searches);
    }

    private StartCount countOf(Start start, long searches) {
        Station station = graph.getStation(start.stationId());
        return new StartCount(start.stationId(), station != null ? station.getName() : null, start.maxTransfers(),
                start.minTransferMinutes(), start.maxTransferMinutes(), start.maxJourneyMinutes(), searches);
    }

    private static Start startOf(ValidSearch search) {
        SearchOptions options = search.options();
        Integer maxJourneyMinutes = search.maxJourneyMinutes() == Integer.MAX_VALUE
                ? null : search.maxJourneyMinutes();
        return new Start(options.startId(), options.maxTransfers(), options.minTransferMins(),
                options.maxTransferMins(), maxJourneyMinutes);
    }
}
