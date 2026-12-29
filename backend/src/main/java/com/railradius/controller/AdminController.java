package com.railradius.controller;

import com.railradius.config.AdminAccess;
import com.railradius.config.AdminSessions;
import com.railradius.dto.GtfsLoadStatus;
import com.railradius.dto.StationSanityReport;
import com.railradius.service.GtfsDataService;
import com.railradius.service.ReachabilityWarmer;
import com.railradius.service.StartCounts;
import com.railradius.service.StationSanity;
import com.railradius.service.UsageCounts;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * The admin's session, statistics and timetable loads, under {@code /api/admin}; feeds are in
 * {@link AdminFeedController}, debug views in {@link AdminDebugController}.
 */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
@Slf4j
public class AdminController {

    private final GtfsDataService gtfsDataService;
    private final ReachabilityWarmer reachabilityWarmer;
    private final AdminSessions adminSessions;
    private final StationSanity stationSanity;
    private final UsageCounts usageCounts;
    private final StartCounts startCounts;

    /**
     * Starts an admin session and sets its id as the admin cookie, so this browser's searches skip the rate limit: its
     * EventSource cannot send the {@value AdminAccess#HEADER} header. Called on dev login.
     */
    @PostMapping("/session")
    public ResponseEntity<Void> startSession(HttpServletRequest request) {
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, adminSessions.start(request).toString())
                .build();
    }

    /** Ends the session in the request's admin cookie, if it carries one, and deletes the cookie (dev logout). */
    @DeleteMapping("/session")
    public ResponseEntity<Void> endSession(HttpServletRequest request) {
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, adminSessions.end(request).toString())
                .build();
    }

    /** What is in the reachability cache and what is being warmed. */
    @GetMapping("/cache-stats")
    public Map<String, Object> getCacheStats() {
        return reachabilityWarmer.getCacheStats();
    }

    /** Page views and searches per day, oldest first. */
    @GetMapping("/usage")
    public List<UsageCounts.DayUsage> getUsage() {
        return usageCounts.perDay();
    }

    /** How often each start station was searched from, per settings, most searched first (#268). */
    @GetMapping("/start-counts")
    public List<StartCounts.StartCount> getStartCounts() {
        return startCounts.mostSearched();
    }

    /** Loads the GTFS zips again, which takes minutes on the full data. */
    @PostMapping("/reload-gtfs")
    public Map<String, Object> reloadGtfs() {
        log.info("Manual GTFS reload triggered via API");

        long start = System.currentTimeMillis();
        gtfsDataService.loadFromFiles();
        long duration = System.currentTimeMillis() - start;

        return Map.of(
                "message", "GTFS data reloaded successfully",
                "durationMs", duration,
                "stats", gtfsDataService.getCacheStats());
    }

    /** Deletes the binary cache file; the served graph stays. */
    @DeleteMapping("/gtfs-cache")
    public Map<String, String> clearGtfsCache() {
        log.info("GTFS cache cleared via API");
        gtfsDataService.clearCache();

        return Map.of("message", "GTFS cache cleared. Use POST /api/admin/reload-gtfs to reload.");
    }

    @GetMapping("/gtfs-stats")
    public Map<String, Object> getGtfsStats() {
        return gtfsDataService.getCacheStats();
    }

    /** What the last load from the zips fixed and flagged among the stops (#115). */
    @GetMapping("/station-sanity")
    public StationSanityReport getStationSanity() {
        return stationSanity.report();
    }

    /** Progress of the running (or last) GTFS load, polled by the admin panel during a reload. */
    @GetMapping("/gtfs-load-status")
    public GtfsLoadStatus getGtfsLoadStatus() {
        return gtfsDataService.getLoadStatus();
    }
}
