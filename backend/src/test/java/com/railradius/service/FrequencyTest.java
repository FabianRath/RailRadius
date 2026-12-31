package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How often a station can be reached the way its path shows (#421), over the 4 weeks from 1 January 2026 unless a test
 * says otherwise. The engine's random timetables hold the counting itself to a full enumeration
 * ({@code engine/src/search/oracle.rs}).
 */
class FrequencyTest {

    @TempDir
    Path tempDir;

    // From 5 to 28 January HT1 runs on all 24 days and HT2, 20 minutes faster, on 6 of them
    @Test
    void everyTrainLittleSlowerThanTheFastestCounts() throws IOException {
        assertThat(frequency(GtfsTestFixtures.load(tempDir, "eta"), "eta:H1", "eta:H2", 0))
                .isEqualTo(new Frequency(24, 30, 28));
    }

    // HT3 runs daily, but takes 70 minutes longer than HT4 on its 6 days
    @Test
    void aMuchSlowerTrainOnOtherDaysDoesNotCount() throws IOException {
        assertThat(frequency(GtfsTestFixtures.load(tempDir, "eta"), "eta:H1", "eta:H3", 0))
                .isEqualTo(new Frequency(6, 6, 28));
    }

    // Z7 is reached by ZT8, from ZT1 (17 weekdays) or ZT7 (6 days at weekends): the shown path runs on weekdays only
    @Test
    void anotherFeederOnOtherDaysCountsThoughTheShownPathDoesNotRunThen() throws IOException {
        assertThat(frequency(GtfsTestFixtures.load(tempDir, "zeta"), "zeta:Z1", "zeta:Z7", 1))
                .isEqualTo(new Frequency(23, 23, 28));
    }

    // ZT4 leaves on Fridays at 22:00 and ZT5 goes on after midnight, on Saturdays
    @Test
    void aJourneyPastMidnightCountsOnTheDayItLeaves() throws IOException {
        assertThat(frequency(GtfsTestFixtures.load(tempDir, "zeta"), "zeta:Z1", "zeta:Z5", 1))
                .isEqualTo(new Frequency(3, 3, 28));
    }

    // On 20 January eta's trains have 12 days left, but for the one to H7 that has dates until March
    @Test
    void aTimetableThatEndsWithinTheFourWeeksCountsOverItsDays() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, LocalDate.of(2026, 1, 20), "eta");

        assertThat(frequency(graph, "eta:H1", "eta:H2", 0)).isEqualTo(new Frequency(12, 16, 12));
    }

    @Test
    void theWholeTimetableIsNotCounted() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir, "eta");
        SearchOptions options = new SearchOptions("eta:H1", 0, 0, 180, NetworkMode.LIVE, SearchHorizon.WHOLE_TIMETABLE);

        CompactResult result = GtfsTestFixtures.search(graph).search(options, NativeReachabilitySearch.NO_DEADLINE,
                round -> { });

        assertThat(result.path("eta:H2")).get().returns(Frequency.NONE, CompactResult.PathSummary::frequency);
    }

    // Feed b has 21 trains until day 10 and one until day 70
    @Test
    void aFeedEndsWithItsLastDayOfMoreThanLeftoverTrains() {
        DayPatterns.Builder patterns = new DayPatterns.Builder();
        int early = patterns.intern(days(1, 10));
        int late = patterns.intern(days(1, 70));
        int always = patterns.intern(ServiceDays.EVERY_DAY);
        List<String> trips = new ArrayList<>(List.of("a:1", "a:2"));
        int[] patternOf = new int[26];
        for (int trip = 0; trip < 21; trip++) {
            trips.add("b:" + trip);
            patternOf[trips.size() - 1] = trip == 20 ? late : early;
        }
        trips.addAll(List.of("bc:1", "a:3", "b:21"));
        patternOf[0] = late;
        patternOf[1] = late;
        patternOf[23] = always;
        patternOf[24] = early;
        patternOf[25] = early;

        FeedEnds ends = FeedEnds.of(PackedStrings.of(trips), patternOf, patterns.build());

        assertThat(ends.firstTrip()).containsExactly(0, 2, 23, 24, 25);
        assertThat(ends.lastDay()).containsExactly(70, 10, FeedEnds.NO_END, 70, 10);
        FeedEnds within = ends.within(5, 25);
        assertThat(within.firstTrip()).containsExactly(0, 18, 19);
        assertThat(within.lastDay()).containsExactly(10, FeedEnds.NO_END, 70);
    }

    private static ServiceDays days(int first, int last) {
        BitSet days = new BitSet();
        days.set(first, last + 1);
        return ServiceDays.of(days, 0);
    }

    private static Frequency frequency(TransitGraph graph, String from, String to, int transfers) {
        CompactResult.PathSummary path = GtfsTestFixtures.liveResult(graph, from, transfers).path(to).orElseThrow();
        assertThat(path.transfers()).isEqualTo(transfers);
        return path.frequency();
    }
}
