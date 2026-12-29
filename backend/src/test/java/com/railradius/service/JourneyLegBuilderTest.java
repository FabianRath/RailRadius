package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import com.railradius.service.SearchRequestValidator.SearchRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.railradius.service.GtfsTestFixtures.VISITOR;
import static org.assertj.core.api.Assertions.assertThat;

class JourneyLegBuilderTest {

    // Two parts of one train, which the load does not join, cut at S2 around midnight
    private static final Map<String, String> CUT_TRAIN = Map.of(
            "agency.txt", "agency_id,agency_name,agency_url,agency_timezone\nA,A,http://a,Europe/Berlin\n",
            "stops.txt", "stop_id,stop_name,stop_lat,stop_lon\nS1,One,50.0,25.0\nS2,Two,50.0,25.3\n"
                    + "S3,Three,50.0,25.6\n",
            "routes.txt", "route_id,route_short_name,route_type\nR,R1,2\n",
            "trips.txt", "route_id,service_id,trip_id,trip_short_name\nR,D,first,100\nR,D,second,100\n",
            "stop_times.txt", "trip_id,arrival_time,departure_time,stop_id,stop_sequence\n"
                    + "first,23:00:00,23:00:00,S1,1\nfirst,23:59:00,23:59:00,S2,2\n"
                    + "second,00:00:00,00:00:00,S2,1\nsecond,00:30:00,00:30:00,S3,2\n",
            "calendar.txt", "service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date\n"
                    + "D,1,1,1,1,1,1,1,20260105,20260329\n");

    @TempDir
    Path tempDir;

    @Test
    void eachPartOfACutTrainIsALegHeadedForItsOwnLastStation() throws IOException {
        assertThat(legs()).filteredOn(leg -> JourneyLegBuilder.LEG_TRAIN.equals(leg.getType()))
                .extracting(JourneyLeg::getHeadsign).containsExactly("Two", "Three");
    }

    private List<JourneyLeg> legs() throws IOException {
        Path zip = GtfsTestFixtures.zipOf(tempDir, CUT_TRAIN);
        Files.copy(zip, Files.createDirectories(tempDir.resolve("gtfs")).resolve("gtfs_cut.zip"));
        TransitGraph graph = GtfsTestFixtures.load(tempDir);
        return GtfsTestFixtures.reachabilityService(graph)
                .journey(VISITOR, new SearchRequest("cut:S1", 2, 0, 180, null, null, null), "cut:S3")
                .orElseThrow().getLegs();
    }
}
