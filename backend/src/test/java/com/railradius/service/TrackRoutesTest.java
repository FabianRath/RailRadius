package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.stream.IntStream;

import static com.railradius.service.TrackTestNetworks.A_LAT;
import static com.railradius.service.TrackTestNetworks.A_LON;
import static com.railradius.service.TrackTestNetworks.C_LAT;
import static com.railradius.service.TrackTestNetworks.C_LON;
import static com.railradius.service.TrackTestNetworks.M_LAT;
import static com.railradius.service.TrackTestNetworks.M_LON;
import static com.railradius.service.TrackTestNetworks.at;
import static com.railradius.service.TrackTestNetworks.positions;
import static org.assertj.core.api.Assertions.assertThat;

class TrackRoutesTest {

    // A straight line along this latitude, its nodes 0.02° (1.5 km) apart, so a station snaps to its own node only
    private static final double LINE_LAT = 48.0;
    // North of the line between A and C, so the rail through it is 2.6 times the straight way
    private static final double NORTH_LAT = 48.08, NORTH_LON = 16.05;

    @TempDir
    Path tempDir;

    @Test
    void theRouteFollowsTheTrackAroundTheBend() {
        TrackNetwork bend = TrackTestNetworks.bend();
        assertThat(positions(bend, TrackRoutes.route(bend, A_LAT, A_LON, C_LAT, C_LON)))
                .containsExactly(at(A_LAT, A_LON), at(M_LAT, M_LON), at(C_LAT, C_LON));
    }

    @Test
    void theRouteRunsInBothDirections() {
        TrackNetwork bend = TrackTestNetworks.bend();
        assertThat(positions(bend, TrackRoutes.route(bend, C_LAT, C_LON, A_LAT, A_LON)))
                .containsExactly(at(C_LAT, C_LON), at(M_LAT, M_LON), at(A_LAT, A_LON));
    }

    @Test
    void aStationWithNoTrackNearbyHasNoRoute() {
        assertThat(TrackRoutes.route(TrackTestNetworks.bend(), A_LAT, A_LON, 49.0, 17.0)).isEmpty();
    }

    @Test
    void aTrackFarLongerThanTheStraightLineIsNoRoute() {
        assertThat(TrackRoutes.route(TrackTestNetworks.farDetour(), A_LAT, A_LON, C_LAT, C_LON)).isEmpty();
    }

    @Test
    void stationsOnTracksThatDontMeetHaveNoRoute() {
        TrackNetwork apart = TrackTestNetworks.network(new double[][] {
                {A_LAT, A_LON}, {A_LAT, A_LON + 0.01}, {C_LAT, C_LON - 0.01}, {C_LAT, C_LON}}, 0, 1, 2, 3);
        assertThat(TrackRoutes.route(apart, A_LAT, A_LON, C_LAT, C_LON)).isEmpty();
    }

    @Test
    void theTrackNextToTheStationWinsOverAShorterRideFromATrackFartherAway() {
        // A track 300 m north of A runs straight to C; the track at A itself bends south first
        TrackNetwork network = TrackTestNetworks.network(new double[][] {
                {A_LAT, A_LON}, {A_LAT - 0.01, A_LON + 0.05}, {C_LAT, C_LON}, {A_LAT + 0.0027, A_LON}},
                0, 1, 1, 2, 3, 2);
        assertThat(positions(network, TrackRoutes.route(network, A_LAT, A_LON, C_LAT, C_LON)))
                .containsExactly(at(A_LAT, A_LON), at(A_LAT - 0.01, A_LON + 0.05), at(C_LAT, C_LON));
    }

    @Test
    void stationsBetweenTheSameTwoJunctionsAreJoinedAlongTheTrackBetweenThem() {
        TrackNetwork line = TrackTestNetworks.network(new double[][] {
                {LINE_LAT, 16.00}, {LINE_LAT, 16.02}, {LINE_LAT, 16.04}, {LINE_LAT, 16.06}, {LINE_LAT, 16.08}},
                0, 1, 1, 2, 2, 3, 3, 4);

        assertThat(line.junctionCount()).as("only the two ends").isEqualTo(2);
        assertThat(positions(line, TrackRoutes.route(line, LINE_LAT, 16.06, LINE_LAT, 16.02)))
                .containsExactly(at(LINE_LAT, 16.06), at(LINE_LAT, 16.04), at(LINE_LAT, 16.02));
    }

    @Test
    void aStationBetweenJunctionsReachesTheTrackBeyondThem() {
        // A line through the junction at 16.04, where a branch leaves north
        double branchLat = LINE_LAT + 0.02;
        TrackNetwork network = TrackTestNetworks.network(new double[][] {
                {LINE_LAT, 16.00}, {LINE_LAT, 16.02}, {LINE_LAT, 16.04}, {LINE_LAT, 16.06}, {branchLat, 16.04}},
                0, 1, 1, 2, 2, 3, 2, 4);

        assertThat(positions(network, TrackRoutes.route(network, LINE_LAT, 16.02, branchLat, 16.04)))
                .containsExactly(at(LINE_LAT, 16.02), at(LINE_LAT, 16.04), at(branchLat, 16.04));
        assertThat(positions(network, TrackRoutes.route(network, branchLat, 16.04, LINE_LAT, 16.02)))
                .containsExactly(at(branchLat, 16.04), at(LINE_LAT, 16.04), at(LINE_LAT, 16.02));
    }

    @Test
    void aStationBetweenTwoFarApartPointsReachesTheTrackBothWays() {
        TrackNetwork line = longPieces();

        assertThat(positions(line, TrackRoutes.route(line, LINE_LAT + 0.001, 16.06, LINE_LAT, 16.12)))
                .containsExactly(at(LINE_LAT, 16.08), at(LINE_LAT, 16.12));
        assertThat(positions(line, TrackRoutes.route(line, LINE_LAT, 16.12, LINE_LAT + 0.001, 16.06)))
                .containsExactly(at(LINE_LAT, 16.12), at(LINE_LAT, 16.08));
        assertThat(positions(line, TrackRoutes.route(line, LINE_LAT + 0.001, 16.06, LINE_LAT, 16.00)))
                .containsExactly(at(LINE_LAT, 16.04), at(LINE_LAT, 16.00));
    }

    @Test
    void stationsBetweenTheSameTwoFarApartPointsAreJoinedStraight() {
        TrackNetwork line = longPieces();
        assertThat(TrackRoutes.route(line, LINE_LAT, 16.05, LINE_LAT, 16.07))
                .hasValueSatisfying(points -> assertThat(points).isEmpty());
    }

    @Test
    void aStationTooFarFromALongPieceHasNoRoute() {
        // 0.004° north is 445 m
        assertThat(TrackRoutes.route(longPieces(), LINE_LAT + 0.004, 16.06, LINE_LAT, 16.12)).isEmpty();
    }

    /** A line whose nodes are 0.04° (3 km) apart. */
    private static TrackNetwork longPieces() {
        return TrackTestNetworks.network(new double[][] {
                {LINE_LAT, 16.00}, {LINE_LAT, 16.04}, {LINE_LAT, 16.08}, {LINE_LAT, 16.12}}, 0, 1, 1, 2, 2, 3);
    }

    @Test
    void aRingOfTrackWithoutJunctionsIsRoutedTheShorterWayRound() {
        // Corners 0 (where the ring gets its junction), 1, 2 far north, 3: from 1 to 3 the way round over 0 is shorter
        TrackNetwork ring = TrackTestNetworks.network(new double[][] {
                {48.00, 16.00}, {48.00, 16.04}, {48.06, 16.04}, {48.03, 16.00}}, 0, 1, 1, 2, 2, 3, 0, 3);

        assertThat(ring.chainCount()).isEqualTo(1);
        assertThat(positions(ring, TrackRoutes.route(ring, 48.00, 16.04, 48.03, 16.00)))
                .containsExactly(at(48.00, 16.04), at(48.00, 16.00), at(48.03, 16.00));
        assertThat(positions(ring, TrackRoutes.route(ring, 48.00, 16.04, 48.06, 16.04)))
                .containsExactly(at(48.00, 16.04), at(48.06, 16.04));
    }

    @Test
    void aTrainStaysOnItsRailLineThoughALightRailLineBesideItIsShorter() {
        // The bend is 10 km, the light rail chord 7.4 km
        TrackNetwork network = TrackTestNetworks.bendWithLightRailChord();
        assertThat(positions(network, TrackRoutes.route(network, A_LAT, A_LON, C_LAT, C_LON)))
                .containsExactly(at(A_LAT, A_LON), at(M_LAT, M_LON), at(C_LAT, C_LON));
    }

    @Test
    void aTrainTakesTheLightRailLineWhereTheRailIsAFarDetour() {
        TrackNetwork network = TrackTestNetworks.farDetourWithLightRailChord();
        assertThat(positions(network, TrackRoutes.route(network, A_LAT, A_LON, C_LAT, C_LON)))
                .containsExactly(at(A_LAT, A_LON), at(C_LAT, C_LON));
    }

    @Test
    void aTramTrainTakesTheTramTrackWhereTheRailIsAFarDetour() {
        TrackNetwork network = TrackTestNetworks.network(new double[][] {
                {A_LAT, A_LON}, {TrackTestNetworks.FAR_LAT, TrackTestNetworks.FAR_LON}, {C_LAT, C_LON}},
                new int[] {0, 1, 1, 2}, new int[0], new int[0], new int[] {0, 2});

        assertThat(positions(network, TrackRoutes.route(network, A_LAT, A_LON, C_LAT, C_LON)))
                .containsExactly(at(A_LAT, A_LON), at(C_LAT, C_LON));
    }

    @Test
    void aTrainTakesALightRailChordThatHalvesItsWayButKeepsToTheRailBesideATramChord() {
        // The rail through the north is 19 km, the chord 7.4 km: light rail costs 14.8 km, tram 29.6 km
        double[][] vertices = {{A_LAT, A_LON}, {NORTH_LAT, NORTH_LON}, {C_LAT, C_LON}};
        int[] rail = {0, 1, 1, 2};
        int[] chord = {0, 2};
        TrackNetwork lightRail = TrackTestNetworks.network(vertices, rail, chord);
        TrackNetwork tram = TrackTestNetworks.network(vertices, rail, new int[0], new int[0], chord);

        assertThat(positions(lightRail, TrackRoutes.route(lightRail, A_LAT, A_LON, C_LAT, C_LON)))
                .containsExactly(at(A_LAT, A_LON), at(C_LAT, C_LON));
        assertThat(positions(tram, TrackRoutes.route(tram, A_LAT, A_LON, C_LAT, C_LON)))
                .containsExactly(at(A_LAT, A_LON), at(NORTH_LAT, NORTH_LON), at(C_LAT, C_LON));
    }

    @Test
    void whereRailTurnsIntoLightRailIsAJunction() {
        TrackNetwork line = TrackTestNetworks.network(new double[][] {
                {LINE_LAT, 16.00}, {LINE_LAT, 16.02}, {LINE_LAT, 16.04}}, new int[] {0, 1}, new int[] {1, 2});

        assertThat(line.junctionCount()).isEqualTo(3);
        assertThat(IntStream.range(0, line.chainCount()).filter(c -> line.kind(c) == TrackNetwork.Kind.LIGHT_RAIL).count()).isEqualTo(1);
    }

    @Test
    void aWrittenNetworkKeepsItsLightRail() throws IOException {
        Path file = tempDir.resolve("tracks.bin");
        TrackTestNetworks.bendWithLightRailChordTrack().write(file, new byte[BinaryBlocks.HASH_BYTES]);

        TrackNetwork read = TrackNetwork.read(file);

        assertThat(IntStream.range(0, read.chainCount()).filter(c -> read.kind(c) == TrackNetwork.Kind.LIGHT_RAIL).count()).isEqualTo(1);
        assertThat(positions(read, TrackRoutes.route(read, A_LAT, A_LON, C_LAT, C_LON)))
                .containsExactly(at(A_LAT, A_LON), at(M_LAT, M_LON), at(C_LAT, C_LON));
    }

    @Test
    void aWrittenNetworkReadsBackWithItsPointsAndChains() throws IOException {
        Path file = tempDir.resolve("tracks.bin");
        TrackTestNetworks.bendTrack().write(file, new byte[BinaryBlocks.HASH_BYTES]);

        TrackNetwork read = TrackNetwork.read(file);

        assertThat(read.pointCount()).isEqualTo(3);
        assertThat(read.junctionCount()).as("A and C").isEqualTo(2);
        assertThat(read.chainCount()).isEqualTo(1);
        assertThat(positions(read, TrackRoutes.route(read, A_LAT, A_LON, C_LAT, C_LON)))
                .containsExactly(at(A_LAT, A_LON), at(M_LAT, M_LON), at(C_LAT, C_LON));
    }
}
