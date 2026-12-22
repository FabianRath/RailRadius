package com.railradius.service;

import com.railradius.dto.AdminLandscape.TrackStretch;
import com.railradius.model.Station;
import com.railradius.service.DailyTrains.StationPair;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.railradius.service.TrackTestNetworks.A_LAT;
import static com.railradius.service.TrackTestNetworks.A_LON;
import static com.railradius.service.TrackTestNetworks.C_LAT;
import static com.railradius.service.TrackTestNetworks.C_LON;
import static com.railradius.service.TrackTestNetworks.M_LAT;
import static com.railradius.service.TrackTestNetworks.M_LON;
import static org.assertj.core.api.Assertions.assertThat;

class TrackTrafficTest {

    private static final double ABOUT_200_M_DEG = 0.0018;
    private static final double ABOUT_1_KM_DEG = 0.01;
    private static final Station A = station("t:A", A_LAT, A_LON);
    private static final Station C = station("t:C", C_LAT, C_LON);
    private static final TrackLines BEND = new TrackLines(TrackTestNetworks.bend(), 10);

    @Test
    void anExpressAddsToTheLineOfTheStationsItPasses() {
        Station nextToTheTrack = station("t:M", M_LAT + ABOUT_200_M_DEG, M_LON);

        List<TrackStretch> stretches = TrackTraffic.of(List.of(A, nextToTheTrack, C),
                Map.of(pair(0, 1), 4.0, pair(1, 2), 2.0, pair(0, 2), 1.5), BEND);

        assertThat(stretches).allMatch(TrackStretch::isOnTrack);
        assertThat(stretches).extracting(TrackStretch::getTrainsPerDay).containsExactlyInAnyOrder(5.5, 3.5);
    }

    @Test
    void aStationAwayFromTheTrackDoesNotCutTheLine() {
        Station awayFromTheTrack = station("t:M", M_LAT + ABOUT_1_KM_DEG, M_LON);

        List<TrackStretch> stretches = TrackTraffic.of(List.of(A, awayFromTheTrack, C), Map.of(pair(0, 2), 1.5), BEND);

        assertThat(stretches).singleElement().satisfies(stretch -> {
            assertThat(stretch.getTrainsPerDay()).isEqualTo(1.5);
            assertThat(stretch.getPoints()).isDeepEqualTo(
                    new float[][] {point(A_LON, A_LAT), point(M_LON, M_LAT), point(C_LON, C_LAT)});
        });
    }

    @Test
    void aPairWithoutTrackIsAStraightLine() {
        List<TrackStretch> stretches = TrackTraffic.of(List.of(A, C), Map.of(pair(0, 1), 1.0),
                GtfsTestFixtures.NO_TRACK_LINES);

        assertThat(stretches).singleElement().satisfies(stretch -> {
            assertThat(stretch.isOnTrack()).isFalse();
            assertThat(stretch.getPoints()).isDeepEqualTo(
                    new float[][] {point(A_LON, A_LAT), point(C_LON, C_LAT)});
        });
    }

    private static StationPair pair(int station, int other) {
        return StationPair.of(station, other);
    }

    private static Station station(String id, double lat, double lon) {
        return Station.builder().id(id).name(id).latitude(lat).longitude(lon).build();
    }

    private static float[] point(double lon, double lat) {
        return new float[] {(float) lon, (float) lat};
    }
}
