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
 * A new search runs with the transfers asked for, so its limits leave out every ride only more transfers could use
 * ({@link ProductiveLimits}); then a search up to the page's highest transfer count starts, round by round (#187),
 * whose rounds {@link #continueSearch} runs while the page waits. A search that differs only in its transfer count
 * is cut from either result, or goes on with that search's rounds.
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
    // The last new search, with the transfers it was asked for
    private static SearchOptions asked;
    private static CompactResult askedResult;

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
        asked = null;
        askedResult = null;
        TransitGraph loaded = TransitGraph.withToday(LocalDate.parse(today));
        BinaryBlocks.Reader in = new BinaryBlocks.Reader(file.copyToJavaArray(), BrowserDataFile.FORMAT_VERSION);
        loaded.serve(BrowserDataFile.read(in));
        graph = loaded;
        search = new CompactReachabilitySearch(loaded);
    }

    /**
     * Searches as the server's stream does: after each round, onRound gets the stations it shows for the first time
     * ({@link ShownStations}), as the stream's summaries. Answers how many stations it showed in all.
     *
     * @throws SearchRefusal if the options are out of bounds
     */
    @JSExport
    public static int search(String startId, int maxTransfers, int minTransferMins, int maxTransferMins,
                             int maxJourneyMins, RoundStations onRound) {
        requireGraph();
        SearchOptions options = new SearchOptions(startId, maxTransfers, minTransferMins, maxTransferMins);
        ShownStations shown = new ShownStations(startId, maxJourneyMins, LEG_BUILDER);
        ServedGraph served = graph.served();
        lastResult = null;
        boolean continues = searched != null && searched.withMaxTransfers(maxTransfers).equals(options);
        // Rounds the search up to the highest count still has to run for this one
        int roundsLeft = !continues ? Integer.MAX_VALUE
                : running == null ? 0 : Math.max(0, maxTransfers + 1 - running.finishedRounds());
        CompactResult result;
        if (roundsLeft == 0) {
            result = continued(maxTransfers, shown, served, onRound);
        } else if (coveredByAsked(options)) {
            result = askedResult;
        } else if (roundsLeft == 1) {
            // Its last round is cheaper than a new search; more of its rounds, without limits, may not be
            result = continued(maxTransfers, shown, served, onRound);
        } else {
            result = searchAsAsked(options, shown, served, onRound);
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
     * come from the server's {@code /station-labels}, of every region.
     */
    @JSExport
    public static String stationLabels() {
        requireGraph();
        return BrowserJson.stationLabels(StationLabels.of(graph));
    }

    /**
     * The search snapshot from every station, rides as store positions (strict) or as stations and times (same
     * result): what the build check compares (#10, #32).
     */
    @JSExport
    public static String snapshot(boolean sameResult) throws IOException {
        requireGraph();
        StringWriter out = new StringWriter();
        new SearchSnapshot(graph, sameResult ? SearchSnapshot.RideFormat.STATIONS_AND_TIMES
                : SearchSnapshot.RideFormat.STORE_POSITIONS).writeEveryStation(out);
        return out.toString();
    }

    /** The search up to the highest transfer count, run on as far as this one needs. */
    private static CompactResult continued(int maxTransfers, ShownStations shown, ServedGraph served,
                                           RoundStations onRound) {
        if (running == null) return finished;
        // The rounds that ran already show at once
        if (running.finishedRounds() > 0) {
            send(onRound, shown.newInResult(running.result().withMaxTransfers(maxTransfers)));
        }
        while (running.finishedRounds() <= maxTransfers
                && nextRound(roundPaths -> send(onRound, shown.newInRound(served, roundPaths)))) {
            continue;
        }
        CompactResult result = running.result();
        if (!running.hasNextRound()) finish(result);
        return result;
    }

    private static boolean coveredByAsked(SearchOptions options) {
        return asked != null && asked.withMaxTransfers(options.maxTransfers()).equals(options)
                && options.maxTransfers() <= asked.maxTransfers();
    }

    /**
     * A new search with only the transfers asked for; then the search up to the highest count starts for
     * {@link #continueSearch}, on the same scratch, so the two never hold one each.
     */
    private static CompactResult searchAsAsked(SearchOptions options, ShownStations shown, ServedGraph served,
                                               RoundStations onRound) {
        if (running != null) running.close();
        running = null;
        finished = null;
        searched = null;
        asked = null;
        askedResult = null;
        CompactReachabilitySearch.RoundSearch exact = search.start(options.startId(), options.maxTransfers(),
                options.minTransferMins(), options.maxTransferMins(), CompactReachabilitySearch.NO_DEADLINE,
                new SearchCounters());
        CompactResult result;
        try {
            while (exact.nextRound(roundPaths -> send(onRound, shown.newInRound(served, roundPaths)))) {
                continue;
            }
            result = exact.result();
        } finally {
            exact.close();
        }
        asked = options;
        askedResult = result;
        if (options.maxTransfers() < SearchOptions.MAX_TRANSFERS) {
            start(options);
        } else {
            searched = options;
            finished = result;
        }
        return result;
    }

    private static void start(SearchOptions options) {
        if (running != null) running.close();
        finished = null;
        searched = null;
        running = search.start(options.startId(), SearchOptions.MAX_TRANSFERS, options.minTransferMins(),
                options.maxTransferMins(), CompactReachabilitySearch.NO_DEADLINE, new SearchCounters());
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
