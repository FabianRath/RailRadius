package com.railradius.controller;

import com.railradius.config.AdminAccess;
import com.railradius.dto.BrowserDataInfo;
import com.railradius.dto.BrowserSearchReport;
import com.railradius.dto.CityStation;
import com.railradius.dto.Coverage;
import com.railradius.dto.LinkedStation;
import com.railradius.dto.ReachableStation;
import com.railradius.dto.RideListJourneyRequest;
import com.railradius.dto.StationSearchResult;
import com.railradius.dto.TimetableEnd;
import com.railradius.model.Station;
import com.railradius.service.BrowserDataManifest;
import com.railradius.service.BrowserDataStore;
import com.railradius.service.LinkedStations;
import com.railradius.service.NetworkMode;
import com.railradius.service.ReachabilityService;
import com.railradius.service.RideListJourneys;
import com.railradius.service.SearchAdmission;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import com.railradius.service.ServedSummaries;
import com.railradius.service.StationSearchIndex;
import com.railradius.service.TransitGraph;
import com.railradius.service.UsageCounts;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.Resource;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api")
public class RailRadiusController {

    // A stream may take this many times the longest a search can wait and run (SearchAdmission.longestWait), for
    // sending the result to a slow client. A timed out stream fails its next send, so its search stops and frees its
    // permit like a gone client's (S36)
    private static final double STREAM_TIMEOUT_FACTOR = 2.5;
    // The gzipped bytes are another representation than the plain ones, so they need an ETag of their own
    private static final String GZIP_ETAG_SUFFIX = "-gz";

    private final ReachabilityService reachabilityService;
    private final TransitGraph transitGraph;
    private final LinkedStations linkedStations;
    private final StationSearchIndex stationSearchIndex;
    private final ServedSummaries servedSummaries;
    private final AsyncTaskExecutor taskExecutor;
    private final AdminAccess adminAccess;
    private final BrowserDataManifest browserDataManifest;
    private final RideListJourneys rideListJourneys;
    private final UsageCounts usageCounts;
    private final long streamTimeoutMs;

    // With @EnableScheduling the task scheduler is an AsyncTaskExecutor too; SSE streams use the task executor
    public RailRadiusController(ReachabilityService reachabilityService, TransitGraph transitGraph,
                               LinkedStations linkedStations, StationSearchIndex stationSearchIndex,
                               ServedSummaries servedSummaries,
                               @Qualifier("applicationTaskExecutor") AsyncTaskExecutor taskExecutor,
                               AdminAccess adminAccess, SearchAdmission admission,
                               BrowserDataManifest browserDataManifest, RideListJourneys rideListJourneys,
                               UsageCounts usageCounts) {
        this.reachabilityService = reachabilityService;
        this.transitGraph = transitGraph;
        this.linkedStations = linkedStations;
        this.stationSearchIndex = stationSearchIndex;
        this.servedSummaries = servedSummaries;
        this.taskExecutor = taskExecutor;
        this.adminAccess = adminAccess;
        this.browserDataManifest = browserDataManifest;
        this.rideListJourneys = rideListJourneys;
        this.usageCounts = usageCounts;
        this.streamTimeoutMs = (long) (admission.longestWait().toMillis() * STREAM_TIMEOUT_FACTOR);
    }
    
    /**
     * Streaming reachability via Server-Sent Events.
     * The frontend connects once and receives station batches as each round of the search finishes.
     *
     * Events emitted:
     *   "stations" — FoundStations: stations with the same number of changes; the journey comes from
     *                /reachability/journey when a station is clicked
     *   "done"     — {"total": N, "calculationTimeMs": M}
     *   "error"    — SearchError: {"reason": "TOO_MANY_SEARCHES", "message": "…", "waitSeconds": 12}, reason a
     *                SearchRefusal.Reason or FAILED, waitSeconds only when over the search budget (SearchRateLimiter)
     *
     * Example:
     *   GET /api/reachability/stations?stationId=de:8011160&maxTransfers=2&minTransferMinutes=5&maxTransferMinutes=180
     *
     * mode is live (the default), theoretical, which also rides expired feeds' trips (#280), or network, which
     * ignores times and days and sends each station with its changes only (#281). horizon is how far ahead the
     * trains' days count (#274): 4w (the default) the next 4 weeks, all the whole timetable. labels is the version
     * (the ETag's) of the start region's /station-labels the page has: with the current one, stations they list come
     * by ID only; without it, or with another, all come whole. numbers is the version of the names files the page has
     * (/tiles/names), empty for none: with it, stations come packed by their number there (NumberedAnswer) once the
     * server has built these files, without the places of the blocks in known.
     */
    @GetMapping(value = "/reachability/stations", produces = "text/event-stream")
    public SseEmitter streamReachability(
            @RequestParam("stationId")           String stationId,
            @RequestParam("maxTransfers")         int maxTransfers,
            @RequestParam(value = "minTransferMinutes", required = false) Integer minTransferMinutes,
            @RequestParam(value = "maxTransferMinutes", required = false) Integer maxTransferMinutes,
            @RequestParam(value = "maxJourneyHours", required = false) Double maxJourneyHours,
            @RequestParam(value = "mode", required = false) String mode,
            @RequestParam(value = "horizon", required = false) String horizon,
            @RequestParam(value = "labels", required = false) String labels,
            @RequestParam(value = "numbers", required = false) String numbers,
            @RequestParam(value = "known", required = false) String known,
            HttpServletRequest httpRequest) {

        SseEmitter emitter = new SseEmitter(streamTimeoutMs);

        SearchRequest req = new SearchRequest(stationId, maxTransfers, minTransferMinutes, maxTransferMinutes,
                maxJourneyHours, mode, horizon);
        // Read here: the servlet request is recycled before the worker runs
        SearchAdmission.Client client = client(httpRequest);

        String labelledRegion = servedSummaries.labelledRegion(stationId, labels).orElse(null);

        taskExecutor.execute(() ->
                reachabilityService.calculateReachabilityStreaming(client, req, labelledRegion,
                        numbers == null ? null : new ReachabilityService.Numbers(numbers, known), emitter));

        return emitter;
    }

    /** The stream's address before its format changed: {@link ReachabilityService#refuseOutdatedPage}. */
    @GetMapping(value = "/reachability/stream", produces = "text/event-stream")
    public SseEmitter refuseOutdatedPage() {
        SseEmitter emitter = new SseEmitter(streamTimeoutMs);
        reachabilityService.refuseOutdatedPage(emitter);
        return emitter;
    }

    /**
     * One reachable station with its journey (path, legs, running days), for the same parameters as the stream; in the
     * network mode its lines and changes without times (#281). 404 if targetId is not reachable within them, 429 if the
     * client is over its budget (a stored result costs 1). targetNumber with numbers, the version of the names files,
     * names the target by its number there in place of targetId; the answer then has pathNumbers, and 410 says the
     * files of that version are gone.
     */
    @GetMapping("/reachability/journey")
    public ResponseEntity<ReachableStation> journey(
            @RequestParam("stationId")           String stationId,
            @RequestParam("maxTransfers")         int maxTransfers,
            @RequestParam(value = "minTransferMinutes", required = false) Integer minTransferMinutes,
            @RequestParam(value = "maxTransferMinutes", required = false) Integer maxTransferMinutes,
            @RequestParam(value = "maxJourneyHours", required = false) Double maxJourneyHours,
            @RequestParam(value = "mode", required = false) String mode,
            @RequestParam(value = "horizon", required = false) String horizon,
            @RequestParam(value = "targetId", required = false) String targetId,
            @RequestParam(value = "targetNumber", required = false) Integer targetNumber,
            @RequestParam(value = "numbers", required = false) String numbers,
            HttpServletRequest httpRequest) throws MissingServletRequestParameterException {
        SearchRequest req = new SearchRequest(stationId, maxTransfers, minTransferMinutes, maxTransferMinutes,
                maxJourneyHours, mode, horizon);
        if (targetNumber != null && numbers != null) {
            return ResponseEntity.of(reachabilityService.journey(client(httpRequest), req, targetNumber, numbers));
        }
        // As Spring refuses a request without a required parameter
        if (targetId == null) throw new MissingServletRequestParameterException("targetId", "String");
        return ResponseEntity.of(reachabilityService.journey(client(httpRequest), req, targetId));
    }

    /**
     * The journey of the rides a browser's search found (#11), built without a search. 400 if the browser data
     * version is not the served one or the rides are no journey within the wait at changes, 429 over the budget.
     */
    @PostMapping("/reachability/ride-journey")
    public ResponseEntity<ReachableStation> rideListJourney(@RequestBody RideListJourneyRequest request,
                                                            HttpServletRequest httpRequest) {
        return ResponseEntity.of(rideListJourneys.journey(client(httpRequest), request));
    }

    /**
     * Counts a search a browser ran on its own copy of the data (#12), next to the server's streams, with its start
     * and settings (#268) if the body has them: the stream's parameters as JSON.
     */
    @PostMapping("/browser-searches")
    public ResponseEntity<Void> browserSearch(@RequestBody(required = false) BrowserSearchReport report,
                                              HttpServletRequest httpRequest) {
        SearchRequest request = report == null ? null : new SearchRequest(report.getStationId(),
                report.getMaxTransfers(), report.getMinTransferMinutes(), report.getMaxTransferMinutes(),
                report.getMaxJourneyHours(), report.getMode(), report.getHorizon());
        usageCounts.countBrowserSearch(client(httpRequest), request);
        return ResponseEntity.noContent().build();
    }

    private SearchAdmission.Client client(HttpServletRequest request) {
        return new SearchAdmission.Client(request.getRemoteAddr(), adminAccess.exemptsSearch(request));
    }

    @GetMapping("/stations/search")
    public List<StationSearchResult> searchStations(
            @RequestParam("q") String query,
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestParam(value = "mode", required = false) String mode) {
        NetworkMode networkMode = NetworkMode.parse(mode);
        List<Station> stations = stationSearchIndex.search(query, limit, networkMode);
        return stations.stream()
                .map(station -> new StationSearchResult(
                        station.getId(),
                        station.getName(),
                        station.getLatitude(),
                        station.getLongitude(),
                        station.getCountry(),
                        transitGraph.stoppingTripCount(station.getId(), networkMode),
                        cityStations(station.getId())
                ))
                .toList();
    }

    /** Null for a station: only a city that is one start has any (#423). */
    private List<CityStation> cityStations(String id) {
        return transitGraph.cityStations(id).map(stations -> stations.stream()
                .map(station -> new CityStation(station.getId(), station.getName(), station.getLatitude(),
                        station.getLongitude(), station.getCountry()))
                .toList()).orElse(null);
    }

    /** An ID its feed has changed since gives the station it stands for now, whose ID the page goes on with (#424). */
    @GetMapping("/stations/{id}")
    public ResponseEntity<LinkedStation> getStation(@PathVariable String id) {
        return ResponseEntity.of(linkedStations.find(id)
                .map(station -> new LinkedStation(station, cityStations(station.getId()))));
    }

    /** Why a search from the station may find nothing (#401): its trains have all run; 404 for an unknown one. */
    @GetMapping("/stations/{id}/timetable-end")
    public ResponseEntity<TimetableEnd> timetableEnd(@PathVariable String id,
            @RequestParam(value = "mode", required = false) String mode) {
        return ResponseEntity.of(servedSummaries.timetableEnd(id, NetworkMode.parse(mode)));
    }
    
    @GetMapping("/stats")
    public Map<String, Object> getStats() {
        return servedSummaries.stats();
    }
    
    /**
     * The stations the map names (#108): of one region as {@code /browser-data} names it (#258), so the page loads
     * only the regions it shows; of every region without one, several MB of JSON on the full data. Each goes out as
     * built once for the served graph, gzipped where the client takes it, and a browser that has it already gets a
     * 304 for its ETag; 404 for a region without stations.
     */
    @GetMapping("/station-labels")
    public ResponseEntity<byte[]> stationLabels(@RequestParam(value = "region", required = false) String region,
            @RequestHeader(value = HttpHeaders.ACCEPT_ENCODING, defaultValue = "") String acceptEncoding) {
        if (region == null) return jsonFileResponse(servedSummaries.stationLabels(), acceptEncoding);
        return servedSummaries.stationLabels(region)
                .map(labels -> jsonFileResponse(labels, acceptEncoding))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * Station ID → its name in the interface language {@code lang}, for each station whose name differs there
     * (#205): city names translated, names without Latin letters romanized. Built once per served graph and sent like
     * the station labels. With {@code untimed} those of the stations that only lines without timetable serve instead
     * (#297), which only the network reach shows.
     */
    @GetMapping("/station-names")
    public ResponseEntity<byte[]> stationNames(@RequestParam(defaultValue = "") String lang,
            @RequestParam(defaultValue = "false") boolean untimed,
            @RequestHeader(value = HttpHeaders.ACCEPT_ENCODING, defaultValue = "") String acceptEncoding) {
        return jsonFileResponse(untimed ? servedSummaries.untimedStationNames(lang)
                : servedSummaries.stationNames(lang), acceptEncoding);
    }

    /**
     * The stations of the served graph and the links between them (#466), which the graph page draws; built once per
     * served graph and sent like the station labels.
     */
    @GetMapping("/graph")
    public ResponseEntity<byte[]> graph(
            @RequestHeader(value = HttpHeaders.ACCEPT_ENCODING, defaultValue = "") String acceptEncoding) {
        return jsonFileResponse(servedSummaries.networkGraph(), acceptEncoding);
    }

    /**
     * A position for each station of {@link #graph} in the picture of the whole network (#488), naming the version of
     * that answer; sent like it. 404 without the layout file.
     */
    @GetMapping("/graph/layout")
    public ResponseEntity<byte[]> graphLayout(
            @RequestHeader(value = HttpHeaders.ACCEPT_ENCODING, defaultValue = "") String acceptEncoding) {
        return servedSummaries.networkLayout()
                .map(layout -> jsonFileResponse(layout, acceptEncoding))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** No-cache with its version as the ETag, so a browser that has it gets a 304; gzipped where the client takes it. */
    private static ResponseEntity<byte[]> jsonFileResponse(ServedSummaries.JsonFile file, String acceptEncoding) {
        ResponseEntity.BodyBuilder response = ResponseEntity.ok()
                .cacheControl(CacheControl.noCache())
                .varyBy(HttpHeaders.ACCEPT_ENCODING)
                .contentType(MediaType.APPLICATION_JSON);
        if (!acceptEncoding.contains(VersionedFileResponse.GZIP)) return response.eTag(file.version()).body(file.json());
        // Tomcat's compression leaves an answer alone that has a Content-Encoding already
        return response.eTag(file.version() + GZIP_ETAG_SUFFIX)
                .header(HttpHeaders.CONTENT_ENCODING, VersionedFileResponse.GZIP)
                .body(file.gzipped());
    }

    /** The countries the mode covers; the live network when the request names no mode (#280). */
    @GetMapping("/coverage")
    public Coverage coverage(@RequestParam(value = "mode", required = false) String mode) {
        return servedSummaries.coverage(NetworkMode.parse(mode));
    }

    /**
     * What a browser searches with (#9, #12); 404 while the data file is built or without a built engine, so the
     * browser searches on the server.
     */
    @GetMapping("/browser-data")
    public ResponseEntity<BrowserDataInfo> browserData() {
        return ResponseEntity.of(browserDataManifest.current());
    }

    /** The file of that version, in Brotli or gzip; 404 for any version but the served graph's. */
    @GetMapping("/browser-data/{version}" + BrowserDataManifest.DATA_SUFFIX)
    public ResponseEntity<Resource> browserDataFile(@PathVariable String version,
            @RequestHeader(value = HttpHeaders.ACCEPT_ENCODING, defaultValue = "") String acceptEncoding)
            throws IOException {
        Optional<BrowserDataStore.Published> published = browserDataManifest.file(version);
        return VersionedFileResponse.negotiated(published.map(BrowserDataStore.Published::file),
                published.flatMap(BrowserDataStore.Published::brotliFile), version, acceptEncoding,
                MediaType.APPLICATION_OCTET_STREAM);
    }

    /** The packed file (#486) of that version, as it is; 404 for any version but the served graph's. */
    @GetMapping("/browser-data/{version}" + BrowserDataManifest.PACKED_SUFFIX)
    public ResponseEntity<Resource> packedBrowserDataFile(@PathVariable String version) throws IOException {
        return VersionedFileResponse.plain(browserDataManifest.packedFile(version),
                MediaType.APPLICATION_OCTET_STREAM);
    }

    /** The update file (#486) of that version, as it is; 404 for any version but the served graph's. */
    @GetMapping("/browser-data/{version}" + BrowserDataManifest.UPDATE_SUFFIX)
    public ResponseEntity<Resource> browserDataUpdateFile(@PathVariable String version) throws IOException {
        return VersionedFileResponse.plain(browserDataManifest.updateFile(version),
                MediaType.APPLICATION_OCTET_STREAM);
    }

    /** 503 while no data is loaded, so an uptime check on the status code alone notices (#2). */
    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        boolean dataLoaded = transitGraph.isDataLoaded();
        return ResponseEntity.status(dataLoaded ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                "status", dataLoaded ? "UP" : "DOWN",
                "dataLoaded", dataLoaded
        ));
    }
}
