package com.railradius.util;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.Month;
import java.time.temporal.TemporalAdjusters;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class GtfsTimeTest {

    @Test
    void parsesTimesPastMidnightOfTheServiceDay() {
        assertThat(GtfsTime.parseSeconds("08:30:15")).isEqualTo(8 * 3600 + 30 * 60 + 15);
        assertThat(GtfsTime.parseSeconds("25:10:00")).isEqualTo(25 * 3600 + 10 * 60);
        assertThat(GtfsTime.parseSeconds("7:05")).isEqualTo(7 * 3600 + 5 * 60);
    }

    @Test
    void blankOrMalformedTimesParseAsZero() {
        assertThat(GtfsTime.parseSeconds(null)).isZero();
        assertThat(GtfsTime.parseSeconds("")).isZero();
        assertThat(GtfsTime.parseSeconds("noon")).isZero();
        assertThat(GtfsTime.parseSeconds("ab:cd")).isZero();
    }

    @Test
    void formatsAsZeroPaddedHoursMinutesSeconds() {
        assertThat(GtfsTime.format(8 * 3600 + 5)).isEqualTo("08:00:05");
        assertThat(GtfsTime.format(25 * 3600)).isEqualTo("25:00:00");
        assertThat(GtfsTime.format(-1)).isEqualTo("00:00:00");
    }

    @Test
    void diffWrapsAcrossMidnightOnlyBelowMinusOneHour() {
        assertThat(GtfsTime.diffMinutes(23 * 3600 + 30 * 60, 10 * 60)).isEqualTo(40);
        assertThat(GtfsTime.diffMinutes(10 * 3600, 9 * 3600 + 30 * 60)).isEqualTo(-30);
        assertThat(GtfsTime.diffMinutes(8 * 3600, 9 * 3600)).isEqualTo(60);
    }

    @Test
    void diffCountsClockMinutesSoPartsAddUpToTheWhole() {
        int departure = GtfsTime.parseSeconds("08:00:00");
        int arrival = GtfsTime.parseSeconds("08:04:30");
        int onwards = GtfsTime.parseSeconds("08:05:00");
        int end = GtfsTime.parseSeconds("08:09:30");

        assertThat(GtfsTime.diffMinutes(departure, end)).isEqualTo(9);
        assertThat(GtfsTime.diffMinutes(departure, arrival) + GtfsTime.diffMinutes(arrival, onwards)
                + GtfsTime.diffMinutes(onwards, end)).isEqualTo(9);
        assertThat(GtfsTime.diffMinutes(GtfsTime.parseSeconds("23:59:30"), 30)).isEqualTo(1);
    }

    // The search engine takes the last Sundays of March and October (engine/src/time.rs): if the EU changes its rule,
    // this fails with the first Java that knows, and the engine has to follow
    @Test
    void theClocksChangeOnTheLastSundaysOfMarchAndOctober() {
        int first = (int) LocalDate.of(2026, 1, 1).toEpochDay();
        int last = (int) LocalDate.of(2036, 12, 31).toEpochDay();

        assertThat(GtfsTime.clockChangeDays(first, last).mapToObj(LocalDate::ofEpochDay))
                .containsExactlyElementsOf(IntStream.rangeClosed(2026, 2036).boxed()
                        .flatMap(year -> Stream.of(Month.MARCH, Month.OCTOBER).map(month -> LocalDate.of(year, month, 1)
                                .with(TemporalAdjusters.lastInMonth(DayOfWeek.SUNDAY)))).toList());
        int change = (int) LocalDate.of(2027, 3, 28).toEpochDay();
        assertThat(GtfsTime.clockChangeDays(change, change)).containsExactly(change);
        assertThat(GtfsTime.clockChangeDays(change + 1, change + 7)).isEmpty();
        assertThat(GtfsTime.clockChangeDays(change - 7, change - 1)).isEmpty();
    }

    @Test
    void theNextDepartureAfterAnArrivalSetsTheWaitAndTheServiceDay() {
        int halfPastMidnight = GtfsTime.parseSeconds("00:30:00");
        int halfPastTwentyFour = GtfsTime.parseSeconds("24:30:00");
        int lateEvening = GtfsTime.parseSeconds("23:30:00");
        int twoDaysOn = GtfsTime.parseSeconds("47:30:00");

        assertThat(GtfsTime.waitMinutes(lateEvening, halfPastTwentyFour)).isEqualTo(60);
        assertThat(GtfsTime.daysToDeparture(lateEvening, halfPastTwentyFour)).isZero();
        assertThat(GtfsTime.waitMinutes(lateEvening, halfPastMidnight)).isEqualTo(60);
        assertThat(GtfsTime.daysToDeparture(lateEvening, halfPastMidnight)).isEqualTo(1);
        assertThat(GtfsTime.waitMinutes(twoDaysOn, halfPastMidnight)).isEqualTo(60);
        assertThat(GtfsTime.daysToDeparture(twoDaysOn, halfPastMidnight)).isEqualTo(2);
        assertThat(GtfsTime.waitSeconds(halfPastMidnight, halfPastTwentyFour)).isZero();
        assertThat(GtfsTime.daysToDeparture(halfPastMidnight, halfPastTwentyFour)).isEqualTo(-1);
    }

    @Test
    void formatsDurationsWithHoursOnlyWhenNeeded() {
        assertThat(GtfsTime.formatDuration(125)).isEqualTo("2h 5m");
        assertThat(GtfsTime.formatDuration(45)).isEqualTo("45m");
        assertThat(GtfsTime.formatDuration(-5)).isEqualTo("0m");
    }
}
