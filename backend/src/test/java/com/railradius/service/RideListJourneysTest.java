package com.railradius.service;

import com.railradius.dto.ReachableStation;
import com.railradius.dto.RideListJourneyRequest;
import com.railradius.dto.RidePosition;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RideListJourneysTest {

    private static final int MIN_WAIT_MINUTES = 0;
    private static final int MAX_WAIT_MINUTES = 180;
    // What SearchRateLimiter charges over the 4 weeks for 10 transfers at the 360-min max wait
    private static final int SMALLEST_BUDGET = 36;

    @TempDir
    Path tempDir;

    // alpha and beta, which most tests ride and none changes
    @TempDir
    static Path borderDir;
    private static Fixture border;

    @BeforeAll
    static void loadBorderFeeds() throws IOException {
        border = fixture(borderDir, GtfsTestFixtures.unlimitedRateLimiter(), "alpha", "beta");
    }

    private record Fixture(TransitGraph graph, BrowserDataStore browserData, RideListJourneys journeys) {

        String version() {
            return browserData.current().getFirst().version();
        }

        CompactResult search(String startId, int maxTransfers) {
            return GtfsTestFixtures.liveResult(graph, startId, maxTransfers);
        }
    }

    private static Fixture fixture(Path dir, SearchRateLimiter rateLimiter, String... feeds) throws IOException {
        TransitGraph graph = GtfsTestFixtures.loadWithWorldBorders(dir.resolve("load"), feeds);
        BrowserDataStore browserData = GtfsTestFixtures.browserDataStore(dir, graph);
        browserData.buildServed();
        return new Fixture(graph, browserData, journeys(browserData, rateLimiter, graph));
    }

    private Fixture fixture(String... feeds) throws IOException {
        return fixture(tempDir, GtfsTestFixtures.unlimitedRateLimiter(), feeds);
    }

    private static RideListJourneys journeys(BrowserDataStore browserData, SearchRateLimiter rateLimiter,
                                             TransitGraph graph) {
        return new RideListJourneys(browserData, rateLimiter, new JourneyLegBuilder(), GtfsTestFixtures.NO_TRACK_LINES,
                graph);
    }

    private static RideListJourneyRequest request(String version, List<CompactResult.Ride> rides) {
        return request(version, null, rides);
    }

    private static RideListJourneyRequest request(String version, String mode, List<CompactResult.Ride> rides) {
        return new RideListJourneyRequest(version, MIN_WAIT_MINUTES, MAX_WAIT_MINUTES, mode, null, rides.stream()
                .map(ride -> new RidePosition(ride.trip(), ride.boardEvent(), ride.alightEvent())).toList());
    }

    private static List<CompactResult.Ride> ridesTo(CompactResult result, String stationId, int transfers) {
        return result.rideList(stationId, transfers).rides();
    }

    @Test
    void everyJourneyBuiltFromItsRidesEqualsTheOneBuiltFromTheSearchResult() throws IOException {
        for (String[] feeds : List.of(new String[] {"alpha", "beta"}, new String[] {"latetrains"},
                new String[] {"zeta"})) {
            Fixture fixture = fixture(feeds);
            JourneyLegBuilder legBuilder = new JourneyLegBuilder();
            List<String> checked = new ArrayList<>();
            for (String startId : fixture.graph().getAllStations().keySet()) {
                CompactResult result = fixture.search(startId, SearchOptions.MAX_TRANSFERS);
                result.forEachStation((stationId, paths) -> {
                    if (stationId.equals(startId)) return;
                    for (CompactResult.PathSummary path : paths) {
                        ReachableStation fromRides = fixture.journeys().journey(VISITOR,
                                request(fixture.version(), ridesTo(result, stationId, path.transfers()))).orElseThrow();
                        assertThat(fromRides).isEqualTo(
                                legBuilder.toReachableStation(result, stationId, path.transfers()).orElseThrow());
                        checked.add(startId + " " + stationId + " " + path.transfers());
                    }
                });
            }
            assertThat(checked).anyMatch(journey -> journey.endsWith(" 1"));
        }
    }

    // The America file's positions start at 0, after Europe's trips and events in the server's store (#258)
    @Test
    void ridesFromTheNorthAmericaFileGiveTheSameJourneyAsTheServersSearch() throws IOException {
        Fixture fixture = fixture("alpha", "beta", "testamerica");
        BrowserDataStore.Published america = fixture.browserData().current().getLast();
        assertThat(america.region()).isEqualTo("north-america");
        TransitGraph browser = TransitGraph.withToday(GtfsTestFixtures.TODAY);
        browser.serve(BrowserDataStoreTest.read(america));
        CompactResult inBrowser = GtfsTestFixtures.liveResult(browser, "testamerica:AM1", 1);
        List<CompactResult.Ride> rides = ridesTo(inBrowser, "testamerica:AM3", 0);
        CompactResult onServer = fixture.search("testamerica:AM1", 1);
        assertThat(ridesTo(onServer, "testamerica:AM3", 0).getFirst().trip()).isGreaterThan(rides.getFirst().trip());

        ReachableStation journey = fixture.journeys().journey(VISITOR, request(america.version(), rides))
                .orElseThrow();

        assertThat(journey).isEqualTo(
                new JourneyLegBuilder().toReachableStation(onServer, "testamerica:AM3", 0).orElseThrow());
    }

    // America has 3 trips: trip 3 of its file would be a European trip of the server's store
    @Test
    void aTripPastTheVersionsRegionIsRejected() throws IOException {
        Fixture fixture = fixture("alpha", "beta", "testamerica");
        BrowserDataStore.Published america = fixture.browserData().current().getLast();
        RideListJourneyRequest request = new RideListJourneyRequest(america.version(), MIN_WAIT_MINUTES,
                MAX_WAIT_MINUTES, null, null, List.of(new RidePosition(3, 0, 1)));

        assertThatThrownBy(() -> fixture.journeys().journey(VISITOR, request))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("trip does not exist");
    }

    @Test
    void ridesOfAnotherDataVersionAreRejected() throws IOException {
        Fixture fixture = border;
        List<CompactResult.Ride> rides = ridesTo(fixture.search("alpha:A1", 1), "beta:B2", 1);

        assertThatThrownBy(() -> fixture.journeys().journey(VISITOR, request("0123456789abcdef", rides)))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("timetable has changed");
    }

    @Test
    void aRideWhoseStopsAreNotOnItsTripIsRejected() throws IOException {
        Fixture fixture = border;
        List<CompactResult.Ride> rides = ridesTo(fixture.search("alpha:A1", 1), "beta:B2", 1);
        CompactResult.Ride second = rides.get(1);
        CompactResult.Ride onFirstTrip = new CompactResult.Ride(rides.getFirst().trip(), second.boardEvent(),
                second.alightEvent());

        assertThatThrownBy(() -> fixture.journeys().journey(VISITOR,
                request(fixture.version(), List.of(rides.getFirst(), onFirstTrip))))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("not on its trip");
    }

    @Test
    void aRideThatAlightsBeforeItBoardsIsRejected() throws IOException {
        Fixture fixture = border;
        CompactResult.Ride ride = ridesTo(fixture.search("alpha:A1", 0), "alpha:A2", 0).getFirst();
        CompactResult.Ride backwards = new CompactResult.Ride(ride.trip(), ride.alightEvent(), ride.boardEvent());

        assertThatThrownBy(() -> fixture.journeys().journey(VISITOR, request(fixture.version(), List.of(backwards))))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("alight after it boards");
    }

    @Test
    void aRideThatBoardsOrAlightsWhereItsTrainLetsNobodyIsRejected() throws IOException {
        Fixture fixture = fixture("nu");
        // NT1 lets nobody off at its second stop and nobody on at its third
        CompactResult.Ride ride = ridesTo(fixture.search("nu:NA", 0), "nu:NE", 0).getFirst();
        CompactResult.Ride toSecond = new CompactResult.Ride(ride.trip(), ride.boardEvent(), ride.boardEvent() + 1);
        CompactResult.Ride fromThird = new CompactResult.Ride(ride.trip(), ride.alightEvent() - 1, ride.alightEvent());

        assertThat(fixture.journeys().journey(VISITOR, request(fixture.version(), List.of(ride)))).isPresent();
        for (CompactResult.Ride forbidden : List.of(toSecond, fromThird)) {
            assertThatThrownBy(() -> fixture.journeys().journey(VISITOR,
                    request(fixture.version(), List.of(forbidden))))
                    .isInstanceOf(SearchRefusal.class).hasMessageContaining("nobody on or off");
        }
    }

    @Test
    void ridesThatDoNotMeetAtAStationAreRejected() throws IOException {
        Fixture fixture = border;
        List<CompactResult.Ride> rides = ridesTo(fixture.search("alpha:A1", 1), "beta:B2", 1);

        assertThatThrownBy(() -> fixture.journeys().journey(VISITOR,
                request(fixture.version(), List.of(rides.get(1), rides.getFirst()))))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("board where the one before it alights");
    }

    @Test
    void aChangeShorterThanTheMinimumWaitIsRejected() throws IOException {
        Fixture fixture = border;
        // The change at Border Town takes 20 min
        RideListJourneyRequest request = request(fixture.version(),
                ridesTo(fixture.search("alpha:A1", 1), "beta:B2", 1));
        request.setMinTransferMinutes(30);

        assertThatThrownBy(() -> fixture.journeys().journey(VISITOR, request))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("outside the allowed wait");
    }

    @Test
    void moreRidesThanTheMostTransfersAllowAreRejected() throws IOException {
        Fixture fixture = border;
        CompactResult.Ride ride = ridesTo(fixture.search("alpha:A1", 0), "alpha:A2", 0).getFirst();

        assertThatThrownBy(() -> fixture.journeys().journey(VISITOR,
                request(fixture.version(), Collections.nCopies(SearchOptions.MAX_TRANSFERS + 2, ride))))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("1 to 11 rides");
        assertThatThrownBy(() -> fixture.journeys().journey(VISITOR, request(fixture.version(), List.of())))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("1 to 11 rides");
    }

    // mu expired, so only the theoretical mode rides its trains (#280)
    @Test
    void ridesOnAnExpiredFeedsTrainGiveAJourneyOnlyInTheTheoreticalMode() throws IOException {
        Fixture fixture = fixture("beta", "mu");
        CompactResult theoretical = GtfsTestFixtures.search(fixture.graph()).search(
                new SearchOptions("beta:B1", 2, MIN_WAIT_MINUTES, MAX_WAIT_MINUTES, NetworkMode.THEORETICAL,
                        SearchHorizon.FOUR_WEEKS), NativeReachabilitySearch.NO_DEADLINE, paths -> {});
        List<CompactResult.Ride> rides = ridesTo(theoretical, "mu:M3", 2);

        assertThat(fixture.journeys().journey(VISITOR, request(fixture.version(), "theoretical", rides)))
                .hasValueSatisfying(journey -> assertThat(journey.getStopId()).isEqualTo("mu:M3"));
        assertThatThrownBy(() -> fixture.journeys().journey(VISITOR, request(fixture.version(), rides)))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("theoretical");
    }

    @Test
    void eachJourneyIsChargedToTheClientButInvalidRidesAreNot() throws IOException {
        Fixture fixture = new Fixture(border.graph(), border.browserData(), journeys(border.browserData(),
                new SearchRateLimiter(SMALLEST_BUDGET, 1, () -> 0L), border.graph()));
        List<CompactResult.Ride> rides = ridesTo(fixture.search("alpha:A1", 1), "beta:B2", 1);
        RideListJourneyRequest valid = request(fixture.version(), rides);
        RideListJourneyRequest invalid = request(fixture.version(), rides.reversed());

        for (int i = 0; i < SMALLEST_BUDGET; i++) {
            assertThat(fixture.journeys().journey(VISITOR, valid)).isPresent();
            assertThatThrownBy(() -> fixture.journeys().journey(VISITOR, invalid))
                    .isInstanceOf(SearchRefusal.class).hasMessageContaining("board where");
        }

        assertThatThrownBy(() -> fixture.journeys().journey(VISITOR, valid))
                .isInstanceOf(SearchRefusal.class).hasMessageContaining("Too many searches");
        assertThat(fixture.journeys().journey(new SearchAdmission.Client(VISITOR.ip(), true), valid)).isPresent();
    }
}
