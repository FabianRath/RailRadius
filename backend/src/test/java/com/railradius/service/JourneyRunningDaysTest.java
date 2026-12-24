package com.railradius.service;

import com.railradius.dto.RunningDays;
import com.railradius.model.Connection;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

class JourneyRunningDaysTest {

    private static final TripInfo NO_INFO = new TripInfo(null, null, null);
    private static final LocalDate DAY_ONE = LocalDate.of(2026, 1, 1);

    @Test
    void weekdayPatternIgnoresAHoliday() {
        ServiceDays weekdays = days(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 30), date ->
                date.getDayOfWeek().getValue() <= 5 && !date.equals(LocalDate.of(2026, 1, 6)));

        RunningDays described = JourneyRunningDays.describe(weekdays, 0).orElseThrow();

        assertThat(described.getWeekdays()).isEqualTo(List.of(1, 2, 3, 4, 5));
        assertThat(described.getDayCount()).isEqualTo(19);
    }

    @Test
    void weekendTrainsRunOnSaturdayAndSunday() {
        ServiceDays weekend = days(LocalDate.of(2026, 1, 10), LocalDate.of(2026, 1, 25), date ->
                date.getDayOfWeek().getValue() >= 6);

        RunningDays described = JourneyRunningDays.describe(weekend, 0).orElseThrow();

        assertThat(described.getWeekdays()).isEqualTo(List.of(6, 7));
        assertThat(described.getDayCount()).isEqualTo(6);
    }

    @Test
    void dailyTrainsRunOnEveryWeekday() {
        ServiceDays daily = days(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 31), date -> true);

        RunningDays described = JourneyRunningDays.describe(daily, 0).orElseThrow();

        assertThat(described.getWeekdays()).isEqualTo(List.of(1, 2, 3, 4, 5, 6, 7));
        assertThat(described.getDayCount()).isEqualTo(27);
    }

    @Test
    void aFewDaysAreIrregular() {
        ServiceDays twoDays = days(LocalDate.of(2026, 1, 6), LocalDate.of(2026, 1, 9),
                date -> date.getDayOfMonth() % 3 == 0);

        assertThat(JourneyRunningDays.describe(twoDays, 0)).hasValue(new RunningDays(List.of(), 2,
                List.of("2026-01-06", "2026-01-09"), "2026-01-09"));
    }

    @Test
    void scatteredDaysWithoutAWeekdayPatternAreCounted() {
        // Mon 5, Tue 13, Wed 21, Thu 29 Jan: each weekday runs once in four weeks
        ServiceDays scattered = days(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 29),
                date -> date.getDayOfMonth() % 8 == 5);

        RunningDays described = JourneyRunningDays.describe(scattered, 0).orElseThrow();

        assertThat(described.getWeekdays()).isEqualTo(List.of());
        assertThat(described.getDayCount()).isEqualTo(4);
    }

    @Test
    void aSingleDayHasNoWeekdayPattern() {
        ServiceDays oneDay = days(LocalDate.of(2025, 12, 12), LocalDate.of(2025, 12, 12), date -> true);

        assertThat(JourneyRunningDays.describe(oneDay, 0))
                .hasValue(new RunningDays(List.of(), 1, List.of("2025-12-12"), "2025-12-12"));
    }

    @Test
    void theNextFiveDatesAreListedWithTheDayCountAndTheLastDay() {
        ServiceDays daily = days(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 31), date -> true);

        RunningDays described = JourneyRunningDays.describe(daily, 0).orElseThrow();

        assertThat(described.getDates())
                .containsExactly("2026-01-05", "2026-01-06", "2026-01-07", "2026-01-08", "2026-01-09");
        assertThat(described.getDayCount()).isEqualTo(27);
        assertThat(described.getLastDate()).isEqualTo("2026-01-31");
    }

    // A train of the Friday service that leaves at 24:30 leaves on Saturday
    @Test
    void aDayOffsetCountsTheDaysOnWhichItLeaves() {
        ServiceDays fridays = days(LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 30),
                date -> date.getDayOfWeek().getValue() == 5);

        RunningDays saturdays = JourneyRunningDays.describe(fridays, 1).orElseThrow();

        assertThat(saturdays.getWeekdays()).containsExactly(6);
        assertThat(saturdays.getDates().getFirst()).isEqualTo("2026-01-03");
    }

    @Test
    void noCalendarDataOrNoDaysGiveNoDescription() {
        assertThat(JourneyRunningDays.describe(ServiceDays.EVERY_DAY, 0)).isEmpty();
        assertThat(JourneyRunningDays.describe(ServiceDays.of(new BitSet(), 0), 0)).isEmpty();
    }

    // A ride to the second visit of a station: the ridden trip's first visit there arrives at another time, so it is
    // not one of its own twins (B37)
    @Test
    void aRideToALoopTripsSecondVisitRunsOnTheDaysOfEveryTripMergedIntoIt() {
        RailNetwork network = new RailNetwork();
        network.addServices(Map.of("x:S1", days(DAY_ONE, DAY_ONE, date -> true),
                "x:S2", days(DAY_ONE.plusDays(1), DAY_ONE.plusDays(1), date -> true)));
        addLoopTrip(network, "x:T1", "x:S1");
        addLoopTrip(network, "x:T2", "x:S2");
        TimetableStore store = TimetableStore.build(network, 0);

        ServiceDays days = JourneyRunningDays.withRide(JourneyRunningDays.SoFar.START, store, store.firstEvent(0),
                store.firstEvent(0) + 3, TransitGraph.withToday(DAY_ONE), SearchHorizon.FOUR_WEEKS).days();

        assertThat(days.epochDays()).containsExactly((int) DAY_ONE.toEpochDay(), (int) DAY_ONE.toEpochDay() + 1);
    }

    /** A → B → C → B. */
    private static void addLoopTrip(RailNetwork network, String tripId, String serviceId) {
        List<String> stops = List.of("x:A", "x:B", "x:C", "x:B");
        network.addTrip(tripId, stops, NO_INFO, serviceId, DataQuality.EXACT);
        for (int leg = 0; leg < stops.size() - 1; leg++) {
            network.addConnection(connection(tripId, stops, leg));
        }
    }

    private static Connection connection(String tripId, List<String> stops, int leg) {
        return Connection.builder().tripId(tripId).routeName("R").fromStopId(stops.get(leg))
                .toStopId(stops.get(leg + 1)).departureTimeSeconds(100 * (2 * leg + 1))
                .arrivalTimeSeconds(100 * (2 * leg + 2)).build();
    }

    private static ServiceDays days(LocalDate first, LocalDate last, Predicate<LocalDate> runs) {
        BitSet bits = new BitSet();
        first.datesUntil(last.plusDays(1)).filter(runs).forEach(date -> bits.set((int) date.toEpochDay()));
        return ServiceDays.of(bits, 0);
    }
}
