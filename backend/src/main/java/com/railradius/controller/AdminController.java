package com.railradius.controller;

import com.railradius.config.AdminAccess;
import com.railradius.config.AdminSessions;
import com.railradius.dto.AdminLandscape;
import com.railradius.dto.AdminNetworkGraph;
import com.railradius.dto.FeedAlertMailResult;
import com.railradius.dto.FeedAlertStatus;
import com.railradius.dto.FeedDownloadResult;
import com.railradius.dto.FeedStatus;
import com.railradius.dto.FeedStorage;
import com.railradius.dto.GtfsLoadStatus;
import com.railradius.dto.StationSanityReport;
import com.railradius.model.Station;
import com.railradius.service.AdminLandscapeView;
import com.railradius.service.AdminNetworkGraphView;
import com.railradius.service.FeedAlerts;
import com.railradius.service.FeedUpdateCenter;
import com.railradius.service.GtfsDataService;
import com.railradius.service.ReachabilityService;
import com.railradius.service.StartCounts;
import com.railradius.service.StationSanity;
import com.railradius.service.TransitGraph;
import com.railradius.service.UsageCounts;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;


@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
@Slf4j
public class AdminController {

    private final GtfsDataService gtfsDataService;
    private final TransitGraph transitGraph;
    private final AdminNetworkGraphView adminNetworkGraphView;
    private final AdminLandscapeView adminLandscapeView;

    /** Debug flag — toggled by POST/DELETE /api/admin/debug/trigger */
    private final AtomicBoolean debugShowAllStations = new AtomicBoolean(false);
    private final ReachabilityService reachabilityService;
    private final FeedUpdateCenter feedUpdateCenter;
    private final FeedAlerts feedAlerts;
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

    /**
     * Show what is currently in the reachability cache and what is being warmed.
     *
     *   curl http://localhost:8080/api/admin/cache-stats
     */
    @GetMapping("/cache-stats")
    public ResponseEntity<Map<String, Object>> getCacheStats() {
        return ResponseEntity.ok(reachabilityService.getCacheStats());
    }

    /**
     * Page views and searches per day, oldest first.
     *
     *   curl http://localhost:8080/api/admin/usage
     */
    @GetMapping("/usage")
    public List<UsageCounts.DayUsage> getUsage() {
        return usageCounts.perDay();
    }

    /**
     * How often each start station was searched from, per settings, most searched first (#268).
     *
     *   curl http://localhost:8080/api/admin/start-counts
     */
    @GetMapping("/start-counts")
    public List<StartCounts.StartCount> getStartCounts() {
        return startCounts.mostSearched();
    }

    /**
     * Reload GTFS data from ZIP files (full reload with deduplication).
     * This can take 5-10 minutes depending on data size.
     * 
     * POST http://localhost:8080/api/admin/reload-gtfs
     */
    @PostMapping("/reload-gtfs")
    public ResponseEntity<Map<String, Object>> reloadGtfs() {
        log.info("Manual GTFS reload triggered via API");
        
        long start = System.currentTimeMillis();
        gtfsDataService.loadFromFiles();
        long duration = System.currentTimeMillis() - start;
        
        return ResponseEntity.ok(Map.of(
            "message", "GTFS data reloaded successfully",
            "durationMs", duration,
            "stats", gtfsDataService.getCacheStats()
        ));
    }

    /**
     * Clear GTFS cache and force reload on next request.
     * 
     * DELETE http://localhost:8080/api/admin/gtfs-cache
     */
    @DeleteMapping("/gtfs-cache")
    public ResponseEntity<Map<String, String>> clearGtfsCache() {
        log.info("GTFS cache cleared via API");
        gtfsDataService.clearCache();
        
        return ResponseEntity.ok(Map.of(
            "message", "GTFS cache cleared. Use POST /api/admin/reload-gtfs to reload."
        ));
    }

    /**
     * Get GTFS cache statistics.
     * 
     * GET http://localhost:8080/api/admin/gtfs-stats
     */
    @GetMapping("/gtfs-stats")
    public ResponseEntity<Map<String, Object>> getGtfsStats() {
        return ResponseEntity.ok(gtfsDataService.getCacheStats());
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

    /** Every GTFS zip with the days its timetable covers. */
    @GetMapping("/feeds")
    public List<FeedStatus> getFeeds() {
        return feedUpdateCenter.statuses();
    }

    /** Disk space of the zips in use and of the replaced ones kept in previous/. */
    @GetMapping("/feeds/storage")
    public FeedStorage getFeedStorage() {
        return feedUpdateCenter.storage();
    }

    /** Downloads a new version of one feed (minutes for the big ones); 404 if it has no download URL. */
    @PostMapping("/feeds/{source}/download")
    public ResponseEntity<FeedDownloadResult> downloadFeed(@PathVariable String source) {
        return feedUpdateCenter.download(source)
                .map(result -> ResponseEntity.status(statusOf(result)).body(result))
                .orElse(ResponseEntity.notFound().build());
    }

    /** Downloads every missing, expired, thinned-out or expiring feed that has a download URL. */
    @PostMapping("/feeds/download-outdated")
    public List<FeedDownloadResult> downloadOutdatedFeeds() {
        return feedUpdateCenter.downloadOutdated();
    }

    /** The daily alert mail about served feeds that end soon: on or off, and the feeds due, paused or not. */
    @GetMapping("/feeds/alerts")
    public FeedAlertStatus getFeedAlerts() {
        return feedAlerts.status();
    }

    @PutMapping("/feeds/alerts")
    public FeedAlertStatus setFeedAlerts(@RequestParam("enabled") boolean enabled) {
        return feedAlerts.setEnabled(enabled);
    }

    /** Mails the current alert now, also while alerts are off, to check the mail setup. */
    @PostMapping("/feeds/alerts/test")
    public FeedAlertMailResult sendTestFeedAlert() {
        return feedAlerts.sendTest();
    }

    /** Leaves a served feed out of the alert mail until its data changes; 404 if it is not served. */
    @PutMapping("/feeds/{source}/alert-pause")
    public ResponseEntity<FeedAlertStatus> pauseFeedAlert(@PathVariable String source) {
        return ResponseEntity.of(feedAlerts.pause(source));
    }

    @DeleteMapping("/feeds/{source}/alert-pause")
    public FeedAlertStatus resumeFeedAlert(@PathVariable String source) {
        return feedAlerts.resume(source);
    }

    private static HttpStatus statusOf(FeedDownloadResult result) {
        return result.getOutcome() == FeedDownloadResult.Outcome.BUSY ? HttpStatus.CONFLICT : HttpStatus.OK;
    }

    // =========================================================================
    // DEBUG ENDPOINTS
    // These allow curl to remotely trigger the in-browser station debug overlay.
    // =========================================================================

    /**
     * Activate debug overlay — shows all stations coloured by connectivity.
     *
     * POST http://localhost:8080/api/admin/debug/trigger
     */
    @PostMapping("/debug/trigger")
    public ResponseEntity<Map<String, Object>> triggerDebug() {
        debugShowAllStations.set(true);
        log.info("Debug overlay triggered — frontend will render all stations");
        return ResponseEntity.ok(Map.of(
            "message", "Debug overlay activated. The browser will pick this up within 2 seconds.",
            "showAllStations", true,
            "stationCount", transitGraph.getAllStations().size()
        ));
    }

    /**
     * Deactivate debug overlay.
     *
     * DELETE http://localhost:8080/api/admin/debug/trigger
     */
    @DeleteMapping("/debug/trigger")
    public ResponseEntity<Map<String, String>> clearDebug() {
        debugShowAllStations.set(false);
        log.info("Debug overlay cleared");
        return ResponseEntity.ok(Map.of("message", "Debug overlay cleared."));
    }

    /**
     * Polled by the frontend every 2 seconds to check whether debug mode is active.
     *
     * GET http://localhost:8080/api/admin/debug/status
     */
    @GetMapping("/debug/status")
    public ResponseEntity<Map<String, Object>> debugStatus() {
        return ResponseEntity.ok(Map.of(
            "showAllStations", debugShowAllStations.get(),
            "stationCount", transitGraph.getAllStations().size()
        ));
    }

    /**
     * Returns all stations with their edge counts for the debug overlay.
     * Sorted by connectivity descending so the most-connected stations are listed first.
     *
     * GET http://localhost:8080/api/admin/debug/stations
     */
    @GetMapping("/debug/stations")
    public ResponseEntity<Map<String, Object>> debugStations() {
        List<Map<String, Object>> stations = transitGraph.getAllStations().values().stream()
            // Like StationSearchIndex, only stations with an outgoing edge; the overlay also needs coordinates
            .filter(s -> s.getLatitude() != null && s.getLongitude() != null)
            .filter(s -> transitGraph.nextStationCount(s.getId()) > 0)
            .map(s -> {
                int edges = transitGraph.nextStationCount(s.getId());
                return Map.<String, Object>of(
                    "id",    s.getId(),
                    "name",  s.getName() != null ? s.getName() : s.getId(),
                    "lat",   s.getLatitude(),
                    "lon",   s.getLongitude(),
                    "edges", edges
                );
            })
            .sorted(Comparator.comparingInt((Map<String, Object> m) ->
                    (Integer) m.get("edges")).reversed())
            .toList();

        log.info("Debug stations requested — returning {} connected rail stations", stations.size());
        return ResponseEntity.ok(Map.of("stations", stations));
    }

    /** The unique station pairs in the loaded timetable graph for the admin visualization. */
    @GetMapping("/debug/network")
    public AdminNetworkGraph debugNetwork() {
        return adminNetworkGraphView.get();
    }

    /** Europe's stations and tracks with their trains per day; the first call after a load takes about 10 s. */
    @GetMapping("/debug/landscape")
    public AdminLandscape debugLandscape() {
        return adminLandscapeView.get();
    }
}