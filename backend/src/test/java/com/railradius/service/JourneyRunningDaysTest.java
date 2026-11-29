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

        assertThat(JourneyRunningDays.describe(weekdays)).hasValue(new RunningDays(List.of(1, 2, 3, 4, 5), 19));
    }

    @Test
    void weekendTrainsRunOnSaturdayAndSunday() {
        ServiceDays weekend = days(LocalDate.of(2026, 1, 10), LocalDate.of(2026, 1, 25), date ->
                date.getDayOfWeek().getValue() >= 6);

        assertThat(JourneyRunningDays.describe(weekend)).hasValue(new RunningDays(List.of(6, 7), 6));
    }

    @Test
    void dailyTrainsRunOnEveryWeekday() {
        ServiceDays daily = days(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 31), date -> true);

        assertThat(JourneyRunningDays.describe(daily)).hasValue(new RunningDays(List.of(1, 2, 3, 4, 5, 6, 7), 27));
    }

    @Test
    void aFewDaysAreIrregular() {
        ServiceDays twoDays = days(LocalDate.of(2026, 1, 6), LocalDate.of(2026, 1, 9),
                date -> date.getDayOfMonth() % 3 == 0);

        assertThat(JourneyRunningDays.describe(twoDays)).hasValue(new RunningDays(List.of(), 2));
    }

    @Test
    void scatteredDaysWithoutAWeekdayPatternAreCounted() {
        // Mon 5, Tue 13, Wed 21, Thu 29 Jan: each weekday runs once in four weeks
        ServiceDays scattered = days(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 29),
                date -> date.getDayOfMonth() % 8 == 5);

        assertThat(JourneyRunningDays.describe(scattered)).hasValue(new RunningDays(List.of(), 4));
    }

    @Test
    void aSingleDayHasNoWeekdayPattern() {
        ServiceDays oneDay = days(LocalDate.of(2025, 12, 12), LocalDate.of(2025, 12, 12), date -> true);

        assertThat(JourneyRunningDays.describe(oneDay)).hasValue(new RunningDays(List.of(), 1));
    }

    @Test
    void noCalendarDataOrNoDaysGiveNoDescription() {
        assertThat(JourneyRunningDays.describe(ServiceDays.EVERY_DAY)).isEmpty();
        assertThat(JourneyRunningDays.describe(ServiceDays.of(new BitSet(), 0))).isEmpty();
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
        TimetableStore store = TimetableStore.build(network);

        ServiceDays days = JourneyRunningDays.withRide(JourneyRunningDays.SoFar.START, store, store.firstEvent(0),
                store.firstEvent(0) + 3, TransitGraph.withToday(DAY_ONE)).days();

        assertThat(days.epochDays()).containsExactly((int) DAY_ONE.toEpochDay(), (int) DAY_ONE.toEpochDay() + 1);
    }

    /** A → B → C → B. */
    private static void addLoopTrip(RailNetwork network, String tripId, String serviceId) {
        List<String> stops = List.of("x:A", "x:B", "x:C", "x:B");
        network.addTrip(tripId, stops, NO_INFO, serviceId);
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
