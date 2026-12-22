package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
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

    private static BitSet oneDay() {
        BitSet bits = new BitSet();
        bits.set(0);
        return bits;
    }

    private RailServices read(Map<String, String> files) throws IOException {
        Path folder = Files.createDirectory(tempDir.resolve("feed"));
        for (Map.Entry<String, String> file : files.entrySet()) {
            Files.writeString(folder.resolve(file.getKey()), file.getValue());
        }
        Path zip = tempDir.resolve("feed.zip");
        GtfsTestFixtures.zipFolder(folder, zip);
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            return RailServices.read(zipFile, "feed");
        }
    }
}
