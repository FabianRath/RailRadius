package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The search oracle on gtfs-mini (S12): searches from every station of the feed combinations in feedCombinations()
 * must match the committed recordings in search-snapshots/, in both modes: strict (rides by trip ID) and same result
 * (rides by stations and times, in same-result/; #32). They search the live network over the next 4 weeks; the
 * theoretical one (#280) is recorded in theoretical/ for the combinations with an expired feed, and the whole
 * timetable (#274), strict, in whole-timetable/ where it differs from the strict one. BinaryCacheStoreTest holds the
 * graph read back from the binary store file to the loaded one. After an intended change of the results, rewrite the
 * recordings with {@code -Dsnapshot.update=true}, explain every changed line, and commit them with the change.
 */
class SearchSnapshotTest {

    private static final Path RECORDING_DIR = Path.of("src/test/resources/search-snapshots");
    private static final Path SAME_RESULT_DIR = RECORDING_DIR.resolve("same-result");
    private static final Path THEORETICAL_DIR = RECORDING_DIR.resolve("theoretical");
    private static final Path WHOLE_TIMETABLE_DIR = RECORDING_DIR.resolve("whole-timetable");
    private static final boolean UPDATE_RECORDINGS = Boolean.getBoolean("snapshot.update");
    // Where a line of a strict dump names its rides
    private static final int RIDES_FIELD = 4;
    // theta's QT1 and QT2 both run Q1 08:00 -> Q2 08:30: a ride from Q1 to Q2 is as good on either
    private static final String START_TO_HUB = "theta:Q1 28800 theta:Q2 30600";

    @TempDir
    Path tempDir;

    static List<List<String>> feedCombinations() {
        return List.of(
                List.of("alpha", "beta"),
                List.of("alpha", "beta", "testamerica"),
                List.of("alpha-fast-train", "beta"),
                List.of("beta", "mu"),
                List.of("channel", "lowcost"),
                List.of("cityham"),
                List.of("epsilon"),
                List.of("eta"),
                List.of("france", "switzerland"),
                List.of("gamma", "delta"),
                List.of("germany"),
                List.of("iota"),
                List.of("kappa", "lambda"),
                List.of("latetrains"),
                List.of("netherlands", "poland"),
                List.of("nu"),
                List.of("xi", "omicron"),
                List.of("omega"),
                List.of("theta"),
                List.of("zeta"));
    }

    @ParameterizedTest
    @MethodSource("feedCombinations")
    void searchesFromEveryStationMatchTheRecordings(List<String> feeds) throws IOException {
        TransitGraph loaded = GtfsTestFixtures.load(tempDir, feeds.toArray(String[]::new));
        String file = String.join("+", feeds) + ".txt";

        String strict = dump(loaded);
        assertMatches(RECORDING_DIR.resolve(file), strict);
        assertMatches(SAME_RESULT_DIR.resolve(file), withoutTripIds(strict));

        // #274: over the whole timetable, the days compare by weekday and 6-week period, as before the 4 weeks
        String wholeTimetable = dump(loaded, SearchSnapshot.RideFormat.TRIP_IDS, NetworkMode.LIVE,
                SearchHorizon.WHOLE_TIMETABLE);
        Path own = WHOLE_TIMETABLE_DIR.resolve(file);
        boolean differs = UPDATE_RECORDINGS ? !wholeTimetable.equals(strict) : Files.exists(own);
        if (UPDATE_RECORDINGS && !differs) Files.deleteIfExists(own);
        assertMatches(differs ? own : RECORDING_DIR.resolve(file), wholeTimetable);
    }

    // The other test derives the same-result text, so the format itself is held to it once
    @Test
    void theSameResultFormatIsTheStrictOneWithoutTripIds() throws IOException {
        TransitGraph loaded = GtfsTestFixtures.load(tempDir, "alpha", "beta");

        assertThat(dump(loaded, SearchSnapshot.RideFormat.STATIONS_AND_TIMES)).isEqualTo(withoutTripIds(dump(loaded)));
    }

    // Only a combination with an expired feed (mu) has theoretical searches that differ from the live ones
    @Test
    void theoreticalSearchesFromEveryStationMatchTheRecordings() throws IOException {
        TransitGraph loaded = GtfsTestFixtures.load(tempDir, "beta", "mu");
        String dump = dump(loaded, SearchSnapshot.RideFormat.TRIP_IDS, NetworkMode.THEORETICAL);
        Path recording = THEORETICAL_DIR.resolve("beta+mu.txt");
        assertMatches(recording, dump);
        TransitGraph readBack = TransitGraph.withToday(GtfsTestFixtures.TODAY);
        readBack.serve(GtfsTestFixtures.binaryCacheStore(tempDir).load().orElseThrow());

        assertThat(dump(readBack, SearchSnapshot.RideFormat.TRIP_IDS, NetworkMode.THEORETICAL).lines())
                .as("read back").containsExactlyElementsOf(Files.readAllLines(recording));
        assertThat(dump).isNotEqualTo(dump(loaded, SearchSnapshot.RideFormat.TRIP_IDS));
    }

    @Test
    void theSearchTakesTheSameOfTwoEquallyGoodTrainsWhateverTheirTripIds() throws IOException {
        TransitGraph original = GtfsTestFixtures.load(tempDir.resolve("original"), "theta");
        // Trips are numbered by what they are (ContentOrder), so QT1 keeps its place before QT2 as QT3 too
        TransitGraph renamed = GtfsTestFixtures.loadEdited(tempDir.resolve("renamed"), "theta",
                feed -> feed.replace("QT1", "QT3"));

        assertThat(linesWith(dump(original, SearchSnapshot.RideFormat.TRIP_IDS), START_TO_HUB))
                .allMatch(line -> line.contains("theta:QT1 " + START_TO_HUB));
        assertThat(linesWith(dump(renamed, SearchSnapshot.RideFormat.TRIP_IDS), START_TO_HUB))
                .allMatch(line -> line.contains("theta:QT3 " + START_TO_HUB));
        assertThat(dump(renamed, SearchSnapshot.RideFormat.STATIONS_AND_TIMES))
                .isEqualTo(dump(original, SearchSnapshot.RideFormat.STATIONS_AND_TIMES));
    }

    @ParameterizedTest
    @CsvSource({
            "08:30:00, 08:31:00", // both trains reach the hub a minute later
            "Q2, Q5",             // another station
            "20260105, 20260106"  // one running day less
    })
    void sameResultCatchesAChangeInTimeStationOrRunningDays(String from, String to) throws IOException {
        TransitGraph original = GtfsTestFixtures.load(tempDir.resolve("original"), "theta");

        TransitGraph changed = GtfsTestFixtures.loadEdited(tempDir.resolve("changed"), "theta",
                feed -> feed.replace(from, to));

        assertThat(dump(changed, SearchSnapshot.RideFormat.STATIONS_AND_TIMES))
                .isNotEqualTo(dump(original, SearchSnapshot.RideFormat.STATIONS_AND_TIMES));
    }

    @Test
    void benchStartsAreTheStationsOfOneSet() {
        List<String> lines = List.of("dev austria:1 Wien Hbf", "full germany:8000105 Frankfurt (Main) Hbf",
                "dev hungary:267 Budapest-Keleti");

        assertThat(SearchSnapshot.benchStarts(lines, "dev")).containsExactly("austria:1", "hungary:267");
    }

    private static void assertMatches(Path recording, String dump) throws IOException {
        if (UPDATE_RECORDINGS) {
            Files.createDirectories(recording.getParent());
            Files.writeString(recording, dump);
        }
        assertThat(dump.lines()).as(recording.toString()).containsExactlyElementsOf(Files.readAllLines(recording));
    }

    /** The same-result dump of the searches behind a strict one: each ride without its train. */
    private static String withoutTripIds(String strict) {
        return strict.lines().map(line -> {
            String[] fields = line.split("\t", -1);
            if (fields.length > RIDES_FIELD) {
                fields[RIDES_FIELD] = fields[RIDES_FIELD].replaceAll("(^|\\| )\\S+ ", "$1");
            }
            return String.join("\t", fields) + "\n";
        }).collect(Collectors.joining());
    }

    static String dump(TransitGraph graph) throws IOException {
        return dump(graph, SearchSnapshot.RideFormat.TRIP_IDS);
    }

    static String dump(TransitGraph graph, SearchSnapshot.RideFormat rideFormat) throws IOException {
        return dump(graph, rideFormat, NetworkMode.LIVE);
    }

    static String dump(TransitGraph graph, SearchSnapshot.RideFormat rideFormat, NetworkMode mode)
            throws IOException {
        return dump(graph, rideFormat, mode, SearchHorizon.FOUR_WEEKS);
    }

    static String dump(TransitGraph graph, SearchSnapshot.RideFormat rideFormat, NetworkMode mode,
                       SearchHorizon horizon) throws IOException {
        Stream<String> cities = graph.served().cities().all().stream().map(City::id);
        return dump(graph, rideFormat, mode, horizon,
                Stream.concat(graph.getAllStations().keySet().stream(), cities).sorted().toList());
    }

    /** The dump of the searches in the mode over the horizon from these starts only. */
    static String dump(TransitGraph graph, SearchSnapshot.RideFormat rideFormat, NetworkMode mode,
                       SearchHorizon horizon, List<String> startIds) throws IOException {
        StringWriter out = new StringWriter();
        new SearchSnapshot(graph, GtfsTestFixtures.search(graph), rideFormat, mode, horizon).write(startIds, out);
        return out.toString();
    }

    /** The lines of a dump that contain the text; at least one. */
    private static List<String> linesWith(String dump, String text) {
        List<String> lines = dump.lines().filter(line -> line.contains(text)).toList();
        assertThat(lines).isNotEmpty();
        return lines;
    }
}
