package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UsageCountsTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 24);
    // What SearchRateLimiter charges over the 4 weeks for 10 transfers at the 360-min max wait
    private static final int SMALLEST_BUDGET = 36;

    @TempDir
    Path tempDir;

    @Test
    void pageViewsAndServerAndBrowserSearchesAreCountedApartUnderToday() {
        UsageCounts counts = countsWithBudget(SMALLEST_BUDGET);

        counts.countPageView();
        counts.countPageView();
        counts.countPageView();
        counts.countBrowserSearch(VISITOR, null);
        counts.countBrowserSearch(VISITOR, null);

        assertThat(counts.perDay()).containsExactly(new UsageCounts.DayUsage("2026-11-24", 3, 0, 2));
    }

    @Test
    void nothingCountedGivesNoDays() {
        assertThat(countsWithBudget(SMALLEST_BUDGET).perDay()).isEmpty();
    }

    // GHSA-3vrx-845j-5xjp: a report costs a token, so a script can't raise the count at will
    @Test
    void aBrowserSearchReportOverTheBudgetIsRefusedAndNotCounted() {
        UsageCounts counts = countsWithBudget(SMALLEST_BUDGET);
        for (int i = 0; i < SMALLEST_BUDGET; i++) counts.countBrowserSearch(VISITOR, null);

        assertThatThrownBy(() -> counts.countBrowserSearch(VISITOR, null)).isInstanceOf(SearchRefusal.class);
        assertThat(counts.perDay()).containsExactly(new UsageCounts.DayUsage("2026-11-24", 0, 0,
                SMALLEST_BUDGET));
    }

    @Test
    void countsSurviveARestartAndKeepCountingOnTop() {
        UsageCounts before = countsWithBudget(SMALLEST_BUDGET);
        before.countPageView();
        before.countBrowserSearch(VISITOR, null);
        before.save();

        UsageCounts after = countsWithBudget(SMALLEST_BUDGET);
        after.load();
        after.countPageView();

        assertThat(after.perDay()).containsExactly(new UsageCounts.DayUsage("2026-11-24", 2, 0, 1));
    }

    @Test
    void anUnreadableFileIsKeptAsideInsteadOfBeingOverwritten() throws IOException {
        Files.writeString(usageFile(), "not json");
        UsageCounts counts = countsWithBudget(SMALLEST_BUDGET);

        counts.load();
        counts.countPageView();
        counts.save();

        assertThat(counts.perDay()).containsExactly(new UsageCounts.DayUsage("2026-11-24", 1, 0, 0));
        assertThat(Files.readString(tempDir.resolve("usage-counts.json.unreadable"))).isEqualTo("not json");
    }

    // The clock stands still, so the budget never refills
    private UsageCounts countsWithBudget(int tokens) {
        return GtfsTestFixtures.usageCounts(TransitGraph.withToday(TODAY), new SearchRateLimiter(tokens, 1, () -> 0L),
                usageFile().toString());
    }

    private Path usageFile() {
        return tempDir.resolve("usage-counts.json");
    }

    @Test
    void aFileWithADateThatIsNoneIsKeptAsideInsteadOfStoppingTheStart() throws IOException {
        Files.writeString(usageFile(),
                "[{\"date\":\"x\",\"pageViews\":1,\"serverSearches\":0,\"browserSearches\":0}]");

        countsWithBudget(SMALLEST_BUDGET).load();

        assertThat(tempDir.resolve("usage-counts.json.unreadable")).exists();
    }
}
