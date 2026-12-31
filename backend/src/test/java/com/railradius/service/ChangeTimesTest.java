package com.railradius.service;

import com.railradius.dto.RideListJourneyRequest;
import com.railradius.dto.RidePosition;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * gtfs-mini's channel feed (#422): its transfers.txt has 15 minutes for Channel London (GB) and Channel Brussels (BE),
 * the tests' change-times.txt counts only the GB one, gives Channel Antwerp 12 minutes and Channel Brussels 50 minutes
 * of check-in (45 anywhere else). The lowcost feed leaves Channel Antwerp too and has 30 minutes for it, which count
 * for a change onto its own trains only. A visitor may wait 0 to 180 minutes unless a test says otherwise.
 */
class ChangeTimesTest {

    private static final String COLOGNE = "channel:CK";
    private static final String BRUSSELS = "channel:CB";
    private static final String ANTWERP = "channel:CA";
    private static final String GHENT = "channel:CG";
    private static final String LONDON = "channel:CL";
    private static final String CAMBRIDGE = "channel:CC";
    private static final String PORTADOWN = "channel:CP";
    private static final String DUBLIN = "channel:CD";
    private static final String OSTEND = "lowcost:LO";
    private static final int MAX_WAIT_MINUTES = 180;

    @TempDir
    static Path tempDir;
    private static TransitGraph graph;

    @BeforeAll
    static void load() throws IOException {
        graph = GtfsTestFixtures.load(tempDir, "channel", "lowcost");
    }

    @Test
    void aChangeNeedsTheStationsPublishedMinimum() {
        // From 10:00 to London 11:30, then 11:50 and not 11:40
        assertThat(minutes(graph, BRUSSELS, CAMBRIDGE, 0)).isEqualTo(160);
    }

    @Test
    void theVisitorsMinimumCountsWhereItIsTheLarger() {
        assertThat(minutes(graph, BRUSSELS, CAMBRIDGE, 45)).isEqualTo(190);
    }

    @Test
    void aStationWithoutAPublishedMinimumNeedsFiveMinutes() {
        // The 09:04 to Antwerp is too close after 09:00, the 09:05 is not
        assertThat(minutes(graph, COLOGNE, ANTWERP, 0)).isEqualTo(170);
    }

    @Test
    void aStationsRuleGivesItsMinimum() {
        // Antwerp's 12 minutes: 10:05 and not 09:58
        assertThat(minutes(graph, COLOGNE, GHENT, 0)).isEqualTo(217);
    }

    @Test
    void changingOntoAChannelTrainTakesTheStationsCheckIn() {
        // From 09:00 the 09:30 and 09:47 leave too soon for 50 minutes of check-in; the 10:00 does not
        assertThat(minutes(graph, COLOGNE, LONDON, 0)).isEqualTo(270);
        assertThat(minutes(graph, COLOGNE, CAMBRIDGE, 0)).isEqualTo(340);
    }

    @Test
    void theStartNeedsNoCheckIn() {
        assertThat(minutes(graph, BRUSSELS, LONDON, 0)).isEqualTo(90);
    }

    @Test
    void aTrainThatStaysOnEitherSideNeedsNoCheckIn() {
        // Belfast (GB) to Dublin (IE), five minutes after the train to Belfast
        assertThat(minutes(graph, PORTADOWN, DUBLIN, 0)).isEqualTo(180);
    }

    @Test
    void onlyAChangeOntoTheOperatorsOwnTrainTakesItsMinutes() {
        // From 09:50 in Antwerp the lowcost 10:10 leaves too soon for its 30 minutes, the 10:25 does not
        assertThat(minutes(graph, COLOGNE, OSTEND, 0)).isEqualTo(255);
        // The other train there needs the station's 12 only
        assertThat(minutes(graph, COLOGNE, GHENT, 0)).isEqualTo(217);
    }

    @Test
    void theStoreReadBackFindsTheSame() throws IOException {
        TransitGraph readBack = TransitGraph.withToday(GtfsTestFixtures.TODAY);
        readBack.serve(GtfsTestFixtures.binaryCacheStore(tempDir).load().orElseThrow());

        assertThat(minutes(readBack, COLOGNE, CAMBRIDGE, 0)).isEqualTo(340);
    }

    @Test
    void theBrowsersFileFindsTheSame(@TempDir Path fileDir) throws IOException {
        Path file = fileDir.resolve("browser-data.bin");
        BrowserDataFileTest.writeOnlyRegion(graph.served(), file);
        TransitGraph browser = TransitGraph.withToday(GtfsTestFixtures.TODAY);
        BrowserDataReader.serve(browser, BrowserDataReader.read(file));

        assertThat(minutes(browser, COLOGNE, CAMBRIDGE, 0)).isEqualTo(340);
    }

    @Test
    void aBrowsersRideListThatChangesTooSoonIsNoJourney(@TempDir Path fileDir) throws IOException {
        BrowserDataStore browserData = GtfsTestFixtures.browserDataStore(fileDir, graph);
        browserData.buildServed();
        RideListJourneys journeys = new RideListJourneys(browserData, GtfsTestFixtures.unlimitedRateLimiter(),
                new JourneyLegBuilder(), GtfsTestFixtures.NO_TRACK_LINES, graph);
        String version = browserData.current().getFirst().version();

        // 47 minutes before the 09:47 to London, whose check-in takes 50
        assertThatThrownBy(() -> journeys.journey(GtfsTestFixtures.VISITOR, request(version,
                ride("channel:F1", COLOGNE, BRUSSELS), ride("channel:E3", BRUSSELS, LONDON))))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("outside the allowed wait");
        // 10 minutes at London, which takes 15
        assertThatThrownBy(() -> journeys.journey(GtfsTestFixtures.VISITOR, request(version,
                ride("channel:E2", BRUSSELS, LONDON), ride("channel:G2", LONDON, CAMBRIDGE))))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("outside the allowed wait");
        // 20 minutes before the lowcost 10:10, which takes its operator's 30
        assertThatThrownBy(() -> journeys.journey(GtfsTestFixtures.VISITOR, request(version,
                ride("channel:D1", BRUSSELS, ANTWERP), ride("lowcost:L1", ANTWERP, OSTEND))))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("outside the allowed wait");
        assertThat(journeys.journey(GtfsTestFixtures.VISITOR, request(version,
                ride("channel:E2", BRUSSELS, LONDON), ride("channel:G3", LONDON, CAMBRIDGE)))).isPresent();
    }

    private static RideListJourneyRequest request(String version, RidePosition... rides) {
        return new RideListJourneyRequest(version, 0, MAX_WAIT_MINUTES, null, null, List.of(rides));
    }

    // The graph has one region, so its file's positions are the store's
    private static RidePosition ride(String tripId, String from, String to) {
        TimetableStore store = graph.served().store();
        int trip = GtfsTestFixtures.tripsOf(store, tripId).findFirst().orElseThrow();
        return new RidePosition(trip, event(store, trip, from), event(store, trip, to));
    }

    private static int event(TimetableStore store, int trip, String station) {
        return IntStream.range(store.firstEvent(trip), store.endEvent(trip))
                .filter(event -> store.stations().id(store.station(event)).equals(station)).findFirst().orElseThrow();
    }

    private static int minutes(TransitGraph searched, String from, String to, int minWaitMinutes) {
        CompactResult result = GtfsTestFixtures.search(searched).search(
                new SearchOptions(from, 2, minWaitMinutes, MAX_WAIT_MINUTES, NetworkMode.LIVE,
                        SearchHorizon.FOUR_WEEKS),
                NativeReachabilitySearch.NO_DEADLINE, round -> { });
        return result.journey(to).durationMinutes();
    }
}
