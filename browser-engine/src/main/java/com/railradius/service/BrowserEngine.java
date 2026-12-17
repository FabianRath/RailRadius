package com.railradius.service;

import com.railradius.dto.ReachableStationSummary;
import org.teavm.jso.JSExport;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

import java.io.IOException;
import java.io.StringWriter;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The browser engine (#7): the server's search on the browser's timetable file ({@link BrowserDataFile}), exported to
 * JavaScript by TeaVM. One graph at a time, of one region (#258), and the last search's result for its stations'
 * rides.
 * <p>
 * Searches run up to the page's highest transfer count, round by round (#187): a search answers once it has the
 * rounds asked for, and {@link #continueSearch} runs the others while the page waits. A search that differs only in
 * its transfer count then goes on from there, or is cut from the finished result.
 */
public final class BrowserEngine {

    private static final JourneyLegBuilder LEG_BUILDER = new JourneyLegBuilder();

    private static TransitGraph graph;
    private static CompactReachabilitySearch search;
    private static CompactResult lastResult;
    private static int lastMaxJourneyMins;
    // The start and waits of the search the rounds belong to, at the transfer count it runs up to
    private static SearchOptions searched;
    // While it has rounds left; then its result in finished
    private static CompactReachabilitySearch.RoundSearch running;
    private static CompactResult finished;

    /** Takes the JSON array of the stations a round shows. */
    @JSFunctor
    public interface RoundStations extends JSObject {
        void accept(String stationsJson);
    }

    private BrowserEngine() {
    }

    /** TeaVM compiles from a main class; the exports are the engine's API. */
    public static void main(String[] args) {
    }

    /**
     * Loads an unzipped browser timetable file in place of the one loaded before, which it drops first, so two regions
     * are never in memory at once; today (yyyy-mm-dd) says which days are past.
     */
    @JSExport
    public static void load(Int8Array file, String today) throws IOException {
        if (running != null) running.close();
        graph = null;
        search = null;
        lastResult = null;
        searched = null;
        running = null;
        finished = null;
        TransitGraph loaded = TransitGraph.withToday(LocalDate.parse(today));
        BinaryBlocks.Reader in = new BinaryBlocks.Reader(file.copyToJavaArray(), BrowserDataFile.FORMAT_VERSION);
        loaded.serve(BrowserDataFile.read(in));
        graph = loaded;
        search = new CompactReachabilitySearch(loaded);
    }

    /**
     * Searches as the server's stream does: after each round, onRound gets the stations it shows for the first time
     * ({@link ShownStations}), as the stream's summaries. Answers how many stations it showed in all. mode is
     * {@code live} or {@code theoretical} ({@link NetworkMode}) and horizon {@code 4w} or {@code all}
     * ({@link SearchHorizon}), named as in the server's requests; the file's trips carry which mode they are in, and
     * their exact days serve either horizon. The network reach (#281) is searched on the server only.
     *
     * @throws SearchRefusal if the options are out of bounds
     * @throws IllegalArgumentException for the network reach
     */
    @JSExport
    public static int search(String startId, int maxTransfers, int minTransferMins, int maxTransferMins,
                             String mode, String horizon, int maxJourneyMins, RoundStations onRound) {
        requireGraph();
        SearchOptions options = new SearchOptions(startId, maxTransfers, minTransferMins, maxTransferMins,
                NetworkMode.parse(mode), SearchHorizon.parse(horizon));
        ShownStations shown = new ShownStations(startId, maxJourneyMins, LEG_BUILDER, options.mode());
        ServedGraph served = graph.served();
        lastResult = null;
        if (searched == null || !searched.withMaxTransfers(maxTransfers).equals(options)) start(options);
        CompactResult result = finished;
        if (running != null) {
            // The rounds that ran already show at once
            if (running.finishedRounds() > 0) {
                send(onRound, shown.newInResult(running.result().withMaxTransfers(maxTransfers)));
            }
            while (running.finishedRounds() <= maxTransfers
                    && nextRound(roundPaths -> send(onRound, shown.newInRound(served, roundPaths)))) {
                continue;
            }
            result = running.result();
            if (!running.hasNextRound()) finish(result);
        }
        result = result.withMaxTransfers(maxTransfers);
        send(onRound, shown.newInResult(result));
        lastResult = result;
        lastMaxJourneyMins = maxJourneyMins;
        return shown.count();
    }

    /**
     * Runs the next round of the last search, which no search shows: true while it has rounds left. The page calls
     * it while it waits, so that raising the transfer count answers at once.
     */
    @JSExport
    public static boolean continueSearch() {
        if (running == null) return false;
        nextRound(roundPaths -> { });
        if (running.hasNextRound()) return true;
        finish(running.result());
        return false;
    }

    /** The rides of the path the last search showed for the station, as JSON, for its journey from the server. */
    @JSExport
    public static String rides(String stationId) {
        if (lastResult == null) throw new IllegalStateException("No search ran");
        CompactResult.PathSummary path = ShownStations.fewestTransfersWithin(lastResult.paths(stationId),
                lastMaxJourneyMins).orElseThrow(() -> new IllegalArgumentException("Not shown: " + stationId));
        return BrowserJson.rides(lastResult.rideList(stationId, path.transfers()).rides());
    }

    /**
     * The loaded region's stations with coordinates (#96), as JSON, its importance how many stations its trips run to
     * without a stop between. The page takes their IDs to know which starts the region has (#258); the map's names
     * come from the server's {@code /station-labels}, of each region the map shows.
     */
    @JSExport
    public static String stationLabels() {
        requireGraph();
        return BrowserJson.stationLabels(StationLabels.of(graph));
    }

    /**
     * The search snapshot from every station in the mode (live or theoretical) over the horizon (4w or all), rides as
     * store positions (strict) or as stations and times (same result): what the build check compares (#10, #32, #280,
     * #274).
     */
    @JSExport
    public static String snapshot(boolean sameResult, String mode, String horizon) throws IOException {
        requireGraph();
        StringWriter out = new StringWriter();
        new SearchSnapshot(graph, sameResult ? SearchSnapshot.RideFormat.STATIONS_AND_TIMES
                : SearchSnapshot.RideFormat.STORE_POSITIONS, NetworkMode.parse(mode), SearchHorizon.parse(horizon))
                .writeEveryStation(out);
        return out.toString();
    }

    private static void start(SearchOptions options) {
        if (running != null) running.close();
        finished = null;
        searched = null;
        running = search.start(options.startId(), SearchOptions.MAX_TRANSFERS, options.minTransferMins(),
                options.maxTransferMins(), options.mode(), options.horizon(), CompactReachabilitySearch.NO_DEADLINE,
                new SearchCounters());
        searched = options.withMaxTransfers(SearchOptions.MAX_TRANSFERS);
    }

    // A round that fails leaves the search half done, so the next search starts afresh
    private static boolean nextRound(Consumer<Map<String, CompactResult.PathSummary>> roundPaths) {
        try {
            return running.nextRound(roundPaths);
        } catch (RuntimeException e) {
            running.close();
            running = null;
            searched = null;
            throw e;
        }
    }

    private static void finish(CompactResult result) {
        finished = result;
        running.close();
        running = null;
    }

    private static void requireGraph() {
        if (graph == null) throw new IllegalStateException("No timetable loaded");
    }

    private static void send(RoundStations onRound, List<ReachableStationSummary> shown) {
        if (!shown.isEmpty()) onRound.accept(BrowserJson.summaries(shown));
    }
}
