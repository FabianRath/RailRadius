package com.railradius.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchCountsTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 24);
    // The cost of the biggest search, the least budget a client can have
    private static final int SMALLEST_BUDGET = 87;

    @Test
    void serverAndBrowserSearchesAreCountedApartUnderToday() {
        SearchCounts counts = countsWithBudget(SMALLEST_BUDGET);

        counts.countServerSearch();
        counts.countBrowserSearch(VISITOR);
        counts.countBrowserSearch(VISITOR);

        assertThat(counts.perDay()).containsExactly(new SearchCounts.DaySearches("2026-11-24", 1, 2));
    }

    @Test
    void noSearchesGiveNoDays() {
        assertThat(countsWithBudget(SMALLEST_BUDGET).perDay()).isEmpty();
    }

    // GHSA-3vrx-845j-5xjp: a report costs a token, so a script can't raise the count at will
    @Test
    void aBrowserSearchReportOverTheBudgetIsRefusedAndNotCounted() {
        SearchCounts counts = countsWithBudget(SMALLEST_BUDGET);
        for (int i = 0; i < SMALLEST_BUDGET; i++) counts.countBrowserSearch(VISITOR);

        assertThatThrownBy(() -> counts.countBrowserSearch(VISITOR)).isInstanceOf(SearchRefusal.class);
        assertThat(counts.perDay()).containsExactly(new SearchCounts.DaySearches("2026-11-24", 0,
                SMALLEST_BUDGET));
    }

    // The clock stands still, so the budget never refills
    private static SearchCounts countsWithBudget(int tokens) {
        return new SearchCounts(TransitGraph.withToday(TODAY), new SearchRateLimiter(tokens, 1, () -> 0L));
    }
}
