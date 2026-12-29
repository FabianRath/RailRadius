package com.railradius.service;

import com.railradius.dto.JourneyLeg;
import com.railradius.dto.ReachableStation;
import com.railradius.model.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static com.railradius.service.TrackTestNetworks.A_LAT;
import static com.railradius.service.TrackTestNetworks.A_LON;
import static com.railradius.service.TrackTestNetworks.C_LAT;
import static com.railradius.service.TrackTestNetworks.C_LON;
import static com.railradius.service.TrackTestNetworks.M_LAT;
import static com.railradius.service.TrackTestNetworks.M_LON;
import static com.railradius.service.TrackTestNetworks.point;
import static com.railradius.service.TrackTestNetworks.station;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class TrackLinesTest {

    private static final Map<String, Station> STATIONS = Map.of(
            "t:A", station("t:A", A_LAT, A_LON),
            "t:C", station("t:C", C_LAT, C_LON),
            "t:X", station("t:X", 49.0, 17.0),
            "t:N", Station.builder().id("t:N").name("No coordinates").build());

    @Test
    void eachStopPairOfATrainLegGetsItsLineAlongTheTracks() {
        ReachableStation journey = journey(List.of("t:A", "t:C", "t:X"), train("t:A", "t:X", 2));

        new TrackLines(TrackTestNetworks.bend(), 10).addTo(journey, STATIONS::get);

        List<float[][]> track = journey.getLegs().getFirst().getTrack();
        assertThat(track).hasSize(2);
        assertThat(track.get(0))
                .isDeepEqualTo(new float[][] {point(A_LON, A_LAT), point(M_LON, M_LAT), point(C_LON, C_LAT)});
        assertThat(track.get(1)).as("no track near X").isNull();
    }

    @Test
    void aCachedLineIsTheOneRouted() {
        TrackLines lines = new TrackLines(TrackTestNetworks.bend(), 10);
        ReachableStation first = journey(List.of("t:A", "t:C"), train("t:A", "t:C", 1));
        ReachableStation again = journey(List.of("t:A", "t:C"), train("t:A", "t:C", 1));

        lines.addTo(first, STATIONS::get);
        lines.addTo(again, STATIONS::get);

        assertThat(again.getLegs().getFirst().getTrack().getFirst())
                .isDeepEqualTo(first.getLegs().getFirst().getTrack().getFirst());
    }

    @Test
    void coverageIsTheShareOfLocatedStationsNearTheTracks() {
        TrackLines lines = new TrackLines(TrackTestNetworks.bend(), 10);

        assertThat(lines.coverage(STATIONS.values())).as("A and C of A, C, X; N has no coordinates")
                .isCloseTo(2.0 / 3, within(1e-9));
    }

    @Test
    void aStationBetweenTwoFarApartPointsOfTheTrackIsCovered() {
        // Half way from A to M, which are 5 km apart
        Station between = Station.builder().id("t:B").latitude((A_LAT + M_LAT) / 2)
                .longitude((A_LON + M_LON) / 2).build();

        assertThat(new TrackLines(TrackTestNetworks.bend(), 10).coverage(List.of(between))).isEqualTo(1);
    }

    @Test
    void aStopWithoutCoordinatesHasNoLine() {
        ReachableStation journey = journey(List.of("t:A", "t:N"), train("t:A", "t:N", 1));

        new TrackLines(TrackTestNetworks.bend(), 10).addTo(journey, STATIONS::get);

        assertThat(journey.getLegs().getFirst().getTrack()).containsExactly((float[][]) null);
    }

    @Test
    void eachTrainLegGetsTheStopsOfItsOwnRideAndTransfersNone() {
        JourneyLeg transfer = JourneyLeg.builder().type("TRANSFER").fromStopId("t:C").toStopId("t:C").build();
        ReachableStation journey = journey(List.of("t:A", "t:C", "t:A"),
                train("t:A", "t:C", 1), transfer, train("t:C", "t:A", 2));

        new TrackLines(TrackTestNetworks.bend(), 10).addTo(journey, STATIONS::get);

        assertThat(journey.getLegs().get(0).getTrack().getFirst()[0]).isEqualTo(point(A_LON, A_LAT));
        assertThat(journey.getLegs().get(1).getTrack()).isNull();
        assertThat(journey.getLegs().get(2).getTrack()).hasSize(1);
        assertThat(journey.getLegs().get(2).getTrack().getFirst()[0]).isEqualTo(point(C_LON, C_LAT));
    }

    @Test
    void aTrainThatPassesItsAlightingStationEarlierIsDrawnToWhereItIsLeft() {
        ReachableStation journey = journey(List.of("t:A", "t:C", "t:A", "t:C"), train("t:A", "t:C", 3));

        new TrackLines(TrackTestNetworks.bend(), 10).addTo(journey, STATIONS::get);

        assertThat(journey.getLegs().getFirst().getTrack()).hasSize(3);
    }

    @Test
    void withoutANetworkTheLegsHaveNoTrack() {
        ReachableStation journey = journey(List.of("t:A", "t:C"), train("t:A", "t:C", 1));

        GtfsTestFixtures.NO_TRACK_LINES.addTo(journey, STATIONS::get);

        assertThat(journey.getLegs().getFirst().getTrack()).isNull();
    }

    @Test
    void aNetworkReadFromItsFileServesAsOneBuiltInPlace(@TempDir Path dir) throws IOException {
        TrackLines lines = new TrackLines(writtenBend(dir).toString(), 10);

        lines.checkCoverage(STATIONS.values());

        assertThat(lines.coverage(STATIONS.values())).isCloseTo(2.0 / 3, within(1e-9));
        assertThat(lines.lineBetween(STATIONS.get("t:A"), STATIONS.get("t:C"))).isPresent();
    }

    @Test
    void aDamagedOrMissingFileLeavesTheLegsWithoutTrack(@TempDir Path dir) throws IOException {
        Path damaged = writtenBend(dir);
        try (FileChannel channel = FileChannel.open(damaged, StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 1);
        }

        for (Path file : List.of(damaged, dir.resolve("missing.bin"))) {
            TrackLines lines = new TrackLines(file.toString(), 10);
            ReachableStation journey = journey(List.of("t:A", "t:C"), train("t:A", "t:C", 1));

            lines.checkCoverage(STATIONS.values());
            lines.addTo(journey, STATIONS::get);

            assertThat(journey.getLegs().getFirst().getTrack()).as(file.toString()).isNull();
            assertThat(lines.lineBetween(STATIONS.get("t:A"), STATIONS.get("t:C"))).isEmpty();
        }
    }

    private static Path writtenBend(Path dir) throws IOException {
        Path file = dir.resolve("rail-tracks.bin");
        TrackTestNetworks.bendTrack().write(file, new byte[BinaryBlocks.HASH_BYTES]);
        return file;
    }

    private static ReachableStation journey(List<String> path, JourneyLeg... legs) {
        return ReachableStation.builder().path(path).legs(List.of(legs)).build();
    }

    private static JourneyLeg train(String fromStopId, String toStopId, int toPathIndex) {
        return JourneyLeg.builder().type(JourneyLegBuilder.LEG_TRAIN).fromStopId(fromStopId).toStopId(toStopId)
                .toPathIndex(toPathIndex).build();
    }
}
