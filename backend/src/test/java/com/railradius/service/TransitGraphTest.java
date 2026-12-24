package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

class TransitGraphTest {

    // #18: a load replaces the served graph whole, so a reader never sees the old graph and the new one mixed
    @Test
    void servingNewDataLeavesTheServedGraphFromBeforeWhole(@TempDir Path dir) throws Exception {
        TransitGraph graph = TransitGraph.withToday(GtfsTestFixtures.TODAY);
        graph.serve(GtfsTestFixtures.network(dir.resolve("alpha"), "alpha").servedData(graph.todayEpochDay()));
        ServedGraph before = graph.served();

        graph.serve(GtfsTestFixtures.network(dir.resolve("omega"), "omega").servedData(graph.todayEpochDay()));

        assertThat(before.station("alpha:A1")).isNotNull();
        assertThat(GtfsTestFixtures.tripInfo(before, "alpha:T1")).isPresent();
        assertThat(before.store().stations().indexOf("alpha:A1")).isPresent();
        assertThat(before.searchIndex().ranked()).extracting("id").contains("alpha:A1");
        assertThat(graph.getStation("alpha:A1")).isNull();
        assertThat(graph.getStation("omega:O1")).isNotNull();
        assertThat(graph.served().searchIndex().ranked()).extracting("id").doesNotContain("alpha:A1");
    }

    // The page takes its own today from this clock too (timetableToday), and a server's zone is often UTC
    @Test
    void todayChangesAtMidnightOnTheTimetablesClock() {
        assertThat(today("2026-01-31T22:59:59Z")).isEqualTo("2026-01-31");
        assertThat(today("2026-01-31T23:00:00Z")).isEqualTo("2026-02-01");
        assertThat(today("2026-07-31T22:00:00Z")).as("in summer time").isEqualTo("2026-08-01");
    }

    private static LocalDate today(String instant) {
        return LocalDate.ofEpochDay(new TransitGraph(() -> Instant.parse(instant)).todayEpochDay());
    }
}
