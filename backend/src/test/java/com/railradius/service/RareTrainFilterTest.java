package com.railradius.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

class RareTrainFilterTest {

    @ParameterizedTest
    @CsvSource({
            "2026-12-24, 2027-01-02, 4", // 10 days
            "2026-12-20, 2027-01-21, 4", // 33 days
            "2026-12-22, 2027-01-31, 5", // 41 days
            "2027-01-04, 2027-02-14, 6", // 42 days
            "2026-12-14, 2027-12-11, 8"
    })
    void aTrainMustRunAsOftenAsAWeeklyOneInTheWeeksOfTheFeed(LocalDate firstDay, LocalDate lastDay, int minRunningDays) {
        assertThat(RareTrainFilter.minRunningDays(new FeedValidity(firstDay, lastDay)))
                .isEqualTo(minRunningDays);
    }
}
