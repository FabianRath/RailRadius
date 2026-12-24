package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.BitSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class FeedClockTest {

    private static final int HOUR_SECONDS = 3600;
    private static final int WINTER_DAY = day(2026, 1, 15);
    private static final int SUMMER_DAY = day(2026, 7, 15);

    @Test
    void aZoneOfTheEuRulesMovesByTheSameAmountAllYear() {
        FeedClock london = new FeedClock(ZoneId.of("Europe/London"), WINTER_DAY);

        assertThat(london.parts(days(WINTER_DAY, SUMMER_DAY), 0))
                .singleElement().extracting(FeedClock.Part::shiftSeconds).isEqualTo(HOUR_SECONDS);
    }

    @Test
    void aZoneWithoutSummerTimeSplitsItsServiceByTheAmount() {
        // Istanbul is UTC+3 all year: two hours ahead of Berlin in winter, one in summer
        FeedClock istanbul = new FeedClock(ZoneId.of("Europe/Istanbul"), WINTER_DAY);

        List<FeedClock.Part> parts = istanbul.parts(days(WINTER_DAY, SUMMER_DAY), 12 * HOUR_SECONDS);

        assertThat(parts).extracting(FeedClock.Part::shiftSeconds, part -> part.days().epochDays().boxed().toList())
                .containsExactly(tuple(-2 * HOUR_SECONDS, List.of(WINTER_DAY)),
                        tuple(-HOUR_SECONDS, List.of(SUMMER_DAY)));
    }

    @Test
    void aTripThatWouldLeaveBeforeMidnightRunsADayEarlier() {
        FeedClock istanbul = new FeedClock(ZoneId.of("Europe/Istanbul"), WINTER_DAY);

        // 01:00 in Istanbul is 23:00 the evening before in Berlin
        assertThat(istanbul.parts(days(WINTER_DAY), HOUR_SECONDS)).singleElement().satisfies(part -> {
            assertThat(part.shiftSeconds()).isEqualTo(22 * HOUR_SECONDS);
            assertThat(part.days().epochDays()).containsExactly(WINTER_DAY - 1);
        });
        ServiceDays days = days(WINTER_DAY);
        assertThat(istanbul.parts(days, 2 * HOUR_SECONDS)).singleElement()
                .extracting(FeedClock.Part::days).isSameAs(days);
    }

    // Berlin's clocks change in the night to 29 March, after the train of that day has left
    @Test
    void aTripADayEarlierCountsTheHourTheReferenceClockSkipsInBetween() {
        FeedClock seoul = new FeedClock(ZoneId.of("Asia/Seoul"), WINTER_DAY);
        int march28 = day(2026, 3, 28);

        List<FeedClock.Part> parts = seoul.parts(days(march28, march28 + 1, march28 + 2), 5 * HOUR_SECONDS);

        // 05:00 in Seoul is 21:00 the evening before in Berlin, and 22:00 from the 30th on
        assertThat(parts).extracting(FeedClock.Part::shiftSeconds, part -> part.days().epochDays().boxed().toList())
                .containsExactly(tuple(16 * HOUR_SECONDS, List.of(march28 - 1, march28)),
                        tuple(17 * HOUR_SECONDS, List.of(march28 + 1)));
    }

    private static int day(int year, int month, int dayOfMonth) {
        return (int) LocalDate.of(year, month, dayOfMonth).toEpochDay();
    }

    private static ServiceDays days(int... epochDays) {
        BitSet bits = new BitSet();
        for (int day : epochDays) {
            bits.set(day - epochDays[0]);
        }
        return ServiceDays.of(bits, epochDays[0]);
    }
}
