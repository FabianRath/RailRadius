package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RailNetworkTest {

    @TempDir
    Path tempDir;

    @Test
    void aStationWhereTrainsOnlyArriveIsConnected() throws IOException {
        Path zip = GtfsTestFixtures.zipOf(tempDir, Map.of(
                "stops.txt", "stop_id,stop_name,stop_lat,stop_lon\nA,Mu Town,47.4,17.6\nB,Mu Lake,47.3,17.7\n",
                "routes.txt", "route_id,route_short_name,route_type\nR,R9,2\n",
                "trips.txt", "route_id,service_id,trip_id\nR,S,T\n",
                "calendar.txt", "service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,"
                        + "end_date\nS,1,1,1,1,1,1,1,20260101,20261231\n",
                "stop_times.txt", "trip_id,arrival_time,departure_time,stop_id,stop_sequence\n"
                        + "T,12:00:00,12:00:00,A,1\nT,12:30:00,12:30:00,B,2\n"));
        Files.move(zip, Files.createDirectories(tempDir.resolve("gtfs")).resolve("gtfs_mu.zip"));

        assertThat(GtfsTestFixtures.network(tempDir).connectedStationCount()).isEqualTo(2);
    }
}
