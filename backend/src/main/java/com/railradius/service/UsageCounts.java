package com.railradius.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Page views and searches per day, totals only: nothing about who viewed or searched. Page views are loads of the map
 * page ({@code PageViewFilter}). Searches are #7's success measure, by where they ran: on the server (each stream,
 * stored results included) or in a browser (each one it reports, #12). A reported browser search costs its client 1
 * token (GHSA-3vrx-845j-5xjp): nothing else checks a report, so free, a script could raise the count at will.
 * Kept in {@code file} across restarts, written every few minutes and at shutdown, so a crash loses only the last few.
 */
@Slf4j
@Service
public class UsageCounts {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String UNREADABLE_SUFFIX = ".unreadable";
    private static final String TEMPORARY_SUFFIX = ".tmp";

    private final TransitGraph graph;
    private final SearchRateLimiter rateLimiter;
    private final Path file;
    private final ConcurrentSkipListMap<Integer, DayCounts> byEpochDay = new ConcurrentSkipListMap<>();

    /** One day's totals: date as yyyy-mm-dd. */
    public record DayUsage(String date, long pageViews, long serverSearches, long browserSearches) {}

    private record DayCounts(LongAdder pageViews, LongAdder serverSearches, LongAdder browserSearches) {
        DayCounts() {
            this(new LongAdder(), new LongAdder(), new LongAdder());
        }
    }

    public UsageCounts(TransitGraph graph, SearchRateLimiter rateLimiter,
                       @Value("${railradius.usage.file:data/usage-counts.json}") String file) {
        this.graph = graph;
        this.rateLimiter = rateLimiter;
        this.file = Path.of(file).toAbsolutePath();
    }

    public void countPageView() {
        today().pageViews().increment();
    }

    public void countServerSearch() {
        today().serverSearches().increment();
    }

    /** @throws SearchRefusal if the client's budget is too low; nothing is counted then */
    public void countBrowserSearch(SearchAdmission.Client client) {
        if (!client.admin()) rateLimiter.chargeLookup(client.ip());
        today().browserSearches().increment();
    }

    /** Every day that had a view or a search, oldest first. */
    public List<DayUsage> perDay() {
        return byEpochDay.entrySet().stream()
                .map(day -> new DayUsage(LocalDate.ofEpochDay(day.getKey()).toString(),
                        day.getValue().pageViews().sum(), day.getValue().serverSearches().sum(),
                        day.getValue().browserSearches().sum()))
                .toList();
    }

    /** Adds the saved days to the counts; an unreadable file is moved aside, so the next save can't erase it. */
    @PostConstruct
    synchronized void load() {
        if (!Files.exists(file)) return;
        try {
            for (DayUsage day : JSON.readValue(file.toFile(), DayUsage[].class)) {
                DayCounts counts = byEpochDay.computeIfAbsent((int) LocalDate.parse(day.date()).toEpochDay(),
                        epochDay -> new DayCounts());
                counts.pageViews().add(day.pageViews());
                counts.serverSearches().add(day.serverSearches());
                counts.browserSearches().add(day.browserSearches());
            }
        } catch (JacksonException | IllegalArgumentException e) {
            Path aside = file.resolveSibling(file.getFileName() + UNREADABLE_SUFFIX);
            log.warn("Usage counts {} not readable, moving it to {}; counting starts over", file, aside, e);
            moveAside(aside);
        }
    }

    /** Written to a temporary file first, so a crash mid-write leaves the last complete file. */
    @Scheduled(fixedDelayString = "${railradius.usage.save-interval:PT5M}",
            initialDelayString = "${railradius.usage.save-interval:PT5M}")
    @PreDestroy
    synchronized void save() {
        if (byEpochDay.isEmpty()) return;
        Path temporary = file.resolveSibling(file.getFileName() + TEMPORARY_SUFFIX);
        try {
            Files.createDirectories(file.getParent());
            JSON.writeValue(temporary.toFile(), perDay());
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | JacksonException e) {
            log.warn("Usage counts not saved to {}", file, e);
        }
    }

    private void moveAside(Path aside) {
        try {
            Files.move(file, aside, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("Unreadable usage counts {} not moved aside; the next save replaces it", file, e);
        }
    }

    private DayCounts today() {
        return byEpochDay.computeIfAbsent(graph.todayEpochDay(), day -> new DayCounts());
    }
}
