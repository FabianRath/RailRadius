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

        assertThat(london.parts(days(WINTER_DAY, SUMMER_DAY)))
                .singleElement().extracting(FeedClock.Part::shiftSeconds).isEqualTo(HOUR_SECONDS);
    }

    @Test
    void aZoneWithoutSummerTimeSplitsItsServiceByTheAmount() {
        // Istanbul is UTC+3 all year: two hours ahead of Berlin in winter, one in summer
        FeedClock istanbul = new FeedClock(ZoneId.of("Europe/Istanbul"), WINTER_DAY);

        List<FeedClock.Part> parts = istanbul.parts(days(WINTER_DAY, SUMMER_DAY));

        assertThat(parts).extracting(FeedClock.Part::shiftSeconds, part -> part.days().epochDays().boxed().toList())
                .containsExactly(tuple(-2 * HOUR_SECONDS, List.of(WINTER_DAY)),
                        tuple(-HOUR_SECONDS, List.of(SUMMER_DAY)));
    }

    @Test
    void aTripThatWouldLeaveBeforeMidnightRunsADayEarlier() {
        FeedClock.Part part = new FeedClock.Part(-2 * HOUR_SECONDS, days(WINTER_DAY));

        FeedClock.Part onReference = FeedClock.onReferenceClock(part, HOUR_SECONDS);

        // 01:00 in Istanbul is 23:00 the evening before in Berlin
        assertThat(onReference.shiftSeconds()).isEqualTo(22 * HOUR_SECONDS);
        assertThat(onReference.days().epochDays()).containsExactly(WINTER_DAY - 1);
        assertThat(FeedClock.onReferenceClock(part, 2 * HOUR_SECONDS)).isSameAs(part);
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
