package com.railradius.service;

import com.railradius.service.SearchRequestValidator.SearchRequest;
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
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Page views and searches per day, totals only: nothing about who viewed or searched. Page views are loads of the map
 * page ({@code PageViewFilter}). Searches are #7's success measure, by where they ran: on the server (each stream,
 * stored results included) or in a browser (each one it reports, #12). A reported browser search costs its client 1
 * token (GHSA-3vrx-845j-5xjp): nothing else checks a report, so free, a script could raise the count at will.
 * Each search's start and settings go to {@link StartCounts} (#268). Kept in {@code file} across restarts, written every
 * few minutes and at shutdown, so a crash loses only the last few.
 */
@Slf4j
@Service
public class UsageCounts {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final TransitGraph graph;
    private final SearchRateLimiter rateLimiter;
    private final SearchRequestValidator validator;
    private final StartCounts startCounts;
    private final Path file;
    private final ConcurrentSkipListMap<Integer, DayCounts> byEpochDay = new ConcurrentSkipListMap<>();

    /** One day's totals: date as yyyy-mm-dd. */
    public record DayUsage(String date, long pageViews, long serverSearches, long browserSearches) {}

    private record DayCounts(LongAdder pageViews, LongAdder serverSearches, LongAdder browserSearches) {
        DayCounts() {
            this(new LongAdder(), new LongAdder(), new LongAdder());
        }
    }

    public UsageCounts(TransitGraph graph, SearchRateLimiter rateLimiter, SearchRequestValidator validator,
                       StartCounts startCounts, @Value("${railradius.usage.file:data/usage-counts.json}") String file) {
        this.graph = graph;
        this.rateLimiter = rateLimiter;
        this.validator = validator;
        this.startCounts = startCounts;
        this.file = Path.of(file).toAbsolutePath();
    }

    public void countPageView() {
        today().pageViews().increment();
    }

    public void countServerSearch(ValidSearch search) {
        today().serverSearches().increment();
        startCounts.count(search);
    }

    /**
     * A search a browser reports, with the request it searched; null from a page that doesn't send it yet, which is
     * counted without a start.
     *
     * @throws SearchRefusal if the request is invalid or the client's budget is too low; nothing is counted then
     */
    public void countBrowserSearch(SearchAdmission.Client client, SearchRequest request) {
        ValidSearch search = request != null ? validator.validate(request) : null;
        if (!client.admin()) rateLimiter.chargeLookup(client.ip());
        today().browserSearches().increment();
        if (search != null) startCounts.count(search);
    }

    /** Every day that had a view or a search, oldest first. */
    public List<DayUsage> perDay() {
        return byEpochDay.entrySet().stream()
                .map(day -> new DayUsage(LocalDate.ofEpochDay(day.getKey()).toString(),
                        day.getValue().pageViews().sum(), day.getValue().serverSearches().sum(),
                        day.getValue().browserSearches().sum()))
                .toList();
    }

    @PostConstruct
    synchronized void load() {
        JsonFiles.readEach(JSON, file, DayUsage[].class, day -> {
            DayCounts counts = byEpochDay.computeIfAbsent((int) LocalDate.parse(day.date()).toEpochDay(),
                    epochDay -> new DayCounts());
            counts.pageViews().add(day.pageViews());
            counts.serverSearches().add(day.serverSearches());
            counts.browserSearches().add(day.browserSearches());
        });
    }

    @Scheduled(fixedDelayString = "${railradius.usage.save-interval:PT5M}",
            initialDelayString = "${railradius.usage.save-interval:PT5M}")
    @PreDestroy
    synchronized void save() {
        if (byEpochDay.isEmpty()) return;
        try {
            JsonFiles.write(JSON.writer(), perDay(), file);
        } catch (IOException e) {
            log.warn("Usage counts not saved to {}", file, e);
        }
    }

    private DayCounts today() {
        return byEpochDay.computeIfAbsent(graph.todayEpochDay(), day -> new DayCounts());
    }
}
