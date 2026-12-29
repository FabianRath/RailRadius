package com.railradius.service;

import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** alpha's train ends at Border Town at 09:00, beta's leaves there for Beta City at 09:20: a train cut in two. */
class KnownFactsCheckTest {

    private static final String PLACES = """
            ## places
            Alpha = 48.2000 16.2000
            Border = 48.0000 17.0000
            Beta City = 47.5000 17.5000
            Nowhere = 10.0000 10.0000
            """;
    // The last day of zeta's weekday trains is 2026-03-29
    private static final LocalDate THREE_WEEKS_BEFORE_THE_END = LocalDate.of(2026, 3, 9);

    @TempDir
    Path tempDir;

    @Test
    void aDirectTrainWithinItsLimitsHolds() throws IOException {
        assertThat(check("## trains\nAlpha > Border: at most 1:05, at least 0:55, at least 1 a day"))
                .extracting(KnownFactsCheck.Finding::status).containsExactly(KnownFactsCheck.Status.OK);
    }

    @Test
    void aTrainHoldsOnlyAtItsTimeOfDay() throws IOException {
        List<KnownFactsCheck.Finding> findings = check("""
                ## trains
                Alpha > Border: leaves 7:55 to 8:05, arrives 8:55 to 9:05
                Alpha > Border: leaves 8:55 to 9:05
                Alpha > Border: arrives 23:30 to 0:30
                """);

        assertThat(findings).extracting(KnownFactsCheck.Finding::cause)
                .containsExactly(null, KnownFactsCheck.Cause.CLOCK, KnownFactsCheck.Cause.CLOCK);
    }

    @Test
    void timesOfDayAreThoseOfTheStationsClocks() throws IOException {
        TransitGraph graph = GtfsTestFixtures.loadWithWorldBorders(tempDir, "testamerica");
        String places = "## places\nNew York = " + place(graph, "testamerica:AM1")
                + "\nTrenton = " + place(graph, "testamerica:AM3") + "\n";

        assertThat(check(places + """
                ## trains
                New York > Trenton: leaves 7:55 to 8:05, arrives 8:55 to 9:05
                ## countries
                US United States: clock America/New_York
                US United States: clock Europe/Berlin
                """, GtfsTestFixtures.TODAY)).extracting(KnownFactsCheck.Finding::cause)
                .containsExactly(null, null, KnownFactsCheck.Cause.ZONE);
    }

    // nu's NT1 sets nobody down at NC and picks nobody up at ND
    @Test
    void aTrainIsDirectOnlyWherePassengersMayBoardAndLeave() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "nu");
        String places = "## places\nStart = " + place(graph, "nu:NA") + "\nBoarding = " + place(graph, "nu:NC")
                + "\nLeaving = " + place(graph, "nu:ND") + "\nEnd = " + place(graph, "nu:NE") + "\n";

        assertThat(check(places + """
                ## trains
                Start > End: at most 1:35
                Start > Boarding: at most 0:25
                Leaving > End: at most 0:30
                """, GtfsTestFixtures.TODAY)).extracting(KnownFactsCheck.Finding::cause)
                .containsExactly(null, KnownFactsCheck.Cause.NOT_DIRECT, KnownFactsCheck.Cause.NOT_DIRECT);
    }

    @Test
    void aTrainThatEndsWhereTheNextOneStartsIsNotDirect() throws IOException {
        KnownFactsCheck.Finding finding = check("## trains\nAlpha > Beta City: at most 2:10").getFirst();

        assertThat(finding.status()).isEqualTo(KnownFactsCheck.Status.FAILED);
        assertThat(finding.cause()).isEqualTo(KnownFactsCheck.Cause.CHANGE);
        assertThat(finding.detail()).contains("2:00");
    }

    @Test
    void aFarTooSlowTrainFailsAndASlightlySlowOneIsOff() throws IOException {
        assertThat(check("## trains\nAlpha > Border: at most 0:30\nAlpha > Border: at most 0:55"))
                .extracting(KnownFactsCheck.Finding::status)
                .containsExactly(KnownFactsCheck.Status.FAILED, KnownFactsCheck.Status.OFF);
    }

    @Test
    void stationsAreLookedForWhereTheyReallyAre() throws IOException {
        assertThat(check("""
                ## stations
                Alpha: one station
                Alpha - Border: two stations
                Alpha North: not a station
                Nowhere: one station
                """)).extracting(KnownFactsCheck.Finding::cause)
                .containsExactly(null, null, KnownFactsCheck.Cause.GHOST, KnownFactsCheck.Cause.NO_STATION);
    }

    @Test
    void twoStationsThatAreOneOnTheMapFail() throws IOException {
        assertThat(check("Alpha again = 48.2000 16.2000\n## stations\nAlpha - Alpha again: two stations"))
                .extracting(KnownFactsCheck.Finding::cause).containsExactly(KnownFactsCheck.Cause.MERGED);
    }

    @Test
    void aPausedFactIsNotCheckedUntilItsDay() throws IOException {
        assertThat(check("## trains\nAlpha > Border: at most 0:30, paused until 2026-01-01"))
                .extracting(KnownFactsCheck.Finding::status).containsExactly(KnownFactsCheck.Status.PAUSED);
    }

    @Test
    void aFeedThatEndsWithinTheWeeksRunsOut() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "zeta");
        String start = place(graph, "zeta:Z1");
        String end = place(graph, "zeta:Z9");

        List<KnownFactsCheck.Finding> findings = check("## places\nStart = " + start + "\nTwin = " + end
                + "\n## trains\nStart > Twin: at most 0:45", THREE_WEEKS_BEFORE_THE_END);

        assertThat(findings).extracting(KnownFactsCheck.Finding::status)
                .containsExactly(KnownFactsCheck.Status.RUNS_OUT);
    }

    // Two feeds, one 8:00 train: one of them also lists a halt and arrives 5 minutes later
    @Test
    void aTrainThatTwoFeedsPublishCountsOnce() {
        TestNetwork network = TestNetwork.of(
                Station.builder().id("x:A").name("Start").latitude(50.0).longitude(8.0).build(),
                Station.builder().id("x:M").name("Halt").latitude(50.5).longitude(8.0).build(),
                Station.builder().id("x:B").name("End").latitude(51.0).longitude(8.0).build());
        network.addTrip("x:T1", List.of("x:A", "x:B"), new TripInfo(null, null, null), null, DataQuality.EXACT);
        network.addLeg("x:T1", "x:A", "x:B", 8 * 3600, 9 * 3600);
        network.addTrip("y:T2", List.of("x:A", "x:M", "x:B"), new TripInfo(null, null, null), null,
                DataQuality.EXACT);
        network.addLeg("y:T2", "x:A", "x:M", 8 * 3600, 8 * 3600 + 1800);
        network.addLeg("y:T2", "x:M", "x:B", 8 * 3600 + 1860, 9 * 3600 + 300);
        StoreFacts facts = new StoreFacts(
                network.built().servedData((int) GtfsTestFixtures.TODAY.toEpochDay()), GtfsTestFixtures.TODAY);

        StoreFacts.DirectTrains direct = facts.directTrains(facts.stationsNamed("Start"),
                facts.stationsNamed("End"), KnownFacts.ClockWindow.ALL_DAY, KnownFacts.ClockWindow.ALL_DAY);

        assertThat(direct.perDay()).containsOnly(1);
        assertThat(direct.fastestMinutes()).isEqualTo(60);
    }

    @Test
    void aLineItCannotReadNamesItself() {
        assertThatThrownBy(() -> facts(PLACES + "## trains\nAlpha > Border: soon"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Alpha > Border: soon");
    }

    @Test
    void theFactsOfTheRealRailwayCanBeRead() {
        assertThat(KnownFacts.read(Path.of("../docs/known-trains.txt")).facts()).isNotEmpty();
    }

    private static String place(TransitGraph graph, String id) {
        return graph.getStation(id).getLatitude() + " " + graph.getStation(id).getLongitude();
    }

    private List<KnownFactsCheck.Finding> check(String facts) throws IOException {
        GtfsTestFixtures.load(tempDir, "alpha", "beta");
        return check(PLACES + facts, GtfsTestFixtures.TODAY);
    }

    private List<KnownFactsCheck.Finding> check(String file, LocalDate today) throws IOException {
        KnownFactsCheck check = new KnownFactsCheck(
                GtfsTestFixtures.binaryCacheStore(tempDir).load().orElseThrow(), today);
        return facts(file).facts().stream().map(check::check).toList();
    }

    private KnownFacts facts(String file) throws IOException {
        return KnownFacts.read(Files.writeString(tempDir.resolve("facts.txt"), file));
    }

    @Test
    void aCutTrainIsFoundAlsoForAFactWithoutATimeLimit() throws IOException {
        assertThat(check("## trains\nAlpha > Beta City: at least 0:01"))
                .extracting(KnownFactsCheck.Finding::cause).containsExactly(KnownFactsCheck.Cause.CHANGE);
    }

    @Test
    void twoStationsWithoutTrainsAreNotReportedAsMerged() throws IOException {
        assertThat(check("## stations\nNowhere - Nowhere: two stations"))
                .extracting(KnownFactsCheck.Finding::cause).containsExactly(KnownFactsCheck.Cause.NO_TRAINS);
    }

    // Numbered parts that take three hours, and unnumbered ones that take 50 minutes
    @Test
    void aTooSlowNumberedCutDoesNotHideAFastOneWithoutNumber() throws IOException {
        Path zip = GtfsTestFixtures.zipOf(tempDir, Map.of(
                "stops.txt", "stop_id,stop_name,stop_lat,stop_lon\nA,Mu Town,47.4,17.6\nB,Mu Lake,47.3,17.9\n"
                        + "C,Mu Hill,47.2,18.2\nD,Mu Ford,47.1,17.9\n",
                "routes.txt", "route_id,route_short_name,route_type\nR,R9,2\n",
                "trips.txt", "route_id,service_id,trip_id,trip_short_name\n"
                        + "R,S,N1,100\nR,S,N2,100\nR,S,U1,\nR,S,U2,\n",
                "calendar.txt", "service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,"
                        + "end_date\nS,1,1,1,1,1,1,1,20260101,20261231\n",
                "stop_times.txt", "trip_id,arrival_time,departure_time,stop_id,stop_sequence\n"
                        + "N1,08:00:00,08:00:00,A,1\nN1,09:00:00,09:00:00,B,2\n"
                        + "N2,09:40:00,09:40:00,B,1\nN2,11:00:00,11:00:00,C,2\n"
                        + "U1,08:10:00,08:10:00,A,1\nU1,08:30:00,08:30:00,D,2\n"
                        + "U2,08:35:00,08:35:00,D,1\nU2,09:00:00,09:00:00,C,2\n"));
        Files.move(zip, Files.createDirectories(tempDir.resolve("gtfs")).resolve("gtfs_mu.zip"));
        GtfsTestFixtures.load(tempDir);

        KnownFactsCheck.Finding finding = check("""
                ## places
                Town = 47.4 17.6
                Hill = 47.2 18.2
                ## trains
                Town > Hill: at most 1:00
                """, GtfsTestFixtures.TODAY).getFirst();

        assertThat(finding.cause()).isEqualTo(KnownFactsCheck.Cause.CHANGE);
        assertThat(finding.detail()).contains("Mu Ford, 0:50");
    }
}
