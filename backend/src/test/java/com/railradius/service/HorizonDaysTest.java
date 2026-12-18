package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.BitSet;

import static org.assertj.core.api.Assertions.assertThat;

class HorizonDaysTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 1, 1);

    @Test
    void eachDateOfTheNextFourWeeksSetsItsOwnBit() {
        long mask = HorizonDays.of(days("2026-01-01", "2026-01-05", "2026-01-28"), epochDay(TODAY));

        assertThat(mask).isEqualTo(1L | 1L << 4 | 1L << 27);
    }

    @Test
    void datesBeforeTodayAndAfterTheHorizonAreLeftOut() {
        assertThat(HorizonDays.of(days("2025-12-31", "2026-01-29", "2026-06-01"), epochDay(TODAY))).isZero();
    }

    @Test
    void serviceWithoutCalendarRunsOnEveryDayOfTheHorizon() {
        assertThat(HorizonDays.of(ServiceDays.EVERY_DAY, epochDay(TODAY))).isEqualTo(HorizonDays.ALL);
        assertThat(Long.bitCount(HorizonDays.ALL)).isEqualTo(HorizonDays.HORIZON_DAYS);
    }

    @Test
    void movingADayForwardIsTheNextDateAndTheLastDayLeavesTheHorizon() {
        assertThat(HorizonDays.movedForward(1L | 1L << 6, 1)).isEqualTo(1L << 1 | 1L << 7);
        assertThat(HorizonDays.movedForward(1L << 27, 1)).isZero();
        assertThat(HorizonDays.movedForward(1L << 6, 0)).isEqualTo(1L << 6);
    }

    private static int epochDay(LocalDate date) {
        return (int) date.toEpochDay();
    }

    private static ServiceDays days(String... dates) {
        BitSet bits = new BitSet();
        int baseDay = epochDay(LocalDate.of(2025, 1, 1));
        for (String date : dates) bits.set(epochDay(LocalDate.parse(date)) - baseDay);
        return ServiceDays.of(bits, baseDay);
    }
}
