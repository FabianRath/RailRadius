package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

class RailServicesTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);

    @TempDir
    Path tempDir;

    @Test
    void aTripAtHeadwaysCountsOncePerDepartureAndABusNotAtAll() throws IOException {
        RailServices services = read(Map.of(
                "routes.txt", "route_id,route_short_name,route_type\nR,R1,2\nB,B1,3\n",
                "trips.txt", "route_id,service_id,trip_id\nR,WD,plain\nR,WD,headway\nB,WD,bus\n",
                "frequencies.txt", "trip_id,start_time,end_time,headway_secs\nheadway,06:00:00,08:00:00,1800\n"));

        assertThat(services.byOperator().values()).containsExactly(Map.of("WD", 5));
    }

    @Test
    void aServiceMissingFromTheCalendarRunsEveryDay() {
        RailServices services = new RailServices(Map.of("Rail", Map.of("MON", 2, "UNKNOWN", 1)));
        Map<String, ServiceDays> calendar = Map.of("MON", ServiceDays.of(oneDay(), (int) MONDAY.toEpochDay()));

        assertThat(services.trainsPerDay(calendar, new FeedValidity(MONDAY, MONDAY.plusDays(2))))
                .isEqualTo(List.of(3, 1, 1));
    }

    // calendar_dates.txt need not be in date order, and may add days before the start of the weekly pattern
    @Test
    void aDayAddedBeforeEveryDaySeenSoFarKeepsTheOthersOnTheirDates() throws IOException {
        Map<String, String> files = Map.of(
                "calendar.txt", "service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,"
                        + "start_date,end_date\nS,1,0,0,0,0,0,0,20260105,20260111\n",
                "calendar_dates.txt", "service_id,date,exception_type\nS,20260102,1\nS,20251225,1\nS,20251224,2\n");

        try (ZipFile zipFile = new ZipFile(GtfsTestFixtures.zipOf(tempDir, files).toFile())) {
            ServiceDays days = ServiceCalendarReader.load(zipFile).get("S");

            assertThat(days.dayCount()).isEqualTo(3);
            assertThat(days.firstEpochDay()).isEqualTo((int) LocalDate.of(2025, 12, 25).toEpochDay());
            assertThat(days.nextEpochDay(days.firstEpochDay() + 1))
                    .isEqualTo((int) LocalDate.of(2026, 1, 2).toEpochDay());
            assertThat(days.lastEpochDay()).isEqualTo((int) MONDAY.toEpochDay());
        }
    }

    private static BitSet oneDay() {
        BitSet bits = new BitSet();
        bits.set(0);
        return bits;
    }

    private RailServices read(Map<String, String> files) throws IOException {
        try (ZipFile zipFile = new ZipFile(GtfsTestFixtures.zipOf(tempDir, files).toFile())) {
            return RailServices.read(zipFile, "feed");
        }
    }
}
