package com.railradius.service;

import com.railradius.model.Station;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Small track networks for the track line tests (#110), east of Vienna. Stations A and C are 7.4 km apart on a
 * west-east line; the track between them bends north through M.
 */
final class TrackTestNetworks {

    static final double A_LAT = 48.00, A_LON = 16.00;
    static final double M_LAT = 48.03, M_LON = 16.05;
    static final double C_LAT = 48.00, C_LON = 16.10;
    // Far north of the line: a track through here is a 110 km detour between A and C
    static final double FAR_LAT = 48.50, FAR_LON = 16.05;

    private TrackTestNetworks() {
    }

    /** A - M - C */
    static TrackNetwork bend() {
        return new TrackNetwork(bendTrack());
    }

    static TrackNetwork.Track bendTrack() {
        return track(new double[][] {{A_LAT, A_LON}, {M_LAT, M_LON}, {C_LAT, C_LON}}, new int[] {0, 1, 1, 2});
    }

    /** A - FAR - C */
    static TrackNetwork farDetour() {
        return network(new double[][] {{A_LAT, A_LON}, {FAR_LAT, FAR_LON}, {C_LAT, C_LON}}, 0, 1, 1, 2);
    }

    /** A - M - C as rail, and a light rail line straight from A to C */
    static TrackNetwork bendWithLightRailChord() {
        return new TrackNetwork(bendWithLightRailChordTrack());
    }

    static TrackNetwork.Track bendWithLightRailChordTrack() {
        return track(new double[][] {{A_LAT, A_LON}, {M_LAT, M_LON}, {C_LAT, C_LON}}, new int[] {0, 1, 1, 2},
                new int[] {0, 2});
    }

    /** The route {@link TrackRoutes} finds, as "lat,lon" since the network numbers points by itself. */
    static List<String> routed(TrackNetwork network, double fromLat, double fromLon, double toLat, double toLon) {
        return TrackRoutes.route(network, fromLat, fromLon, toLat, toLon)
                .map(points -> Arrays.stream(points).mapToObj(p -> at(network.lat(p), network.lon(p))).toList())
                .orElse(List.of());
    }

    static String at(double lat, double lon) {
        return lat + "," + lon;
    }

    static Station station(String id, double lat, double lon) {
        return Station.builder().id(id).name(id).latitude(lat).longitude(lon).build();
    }

    /** A point as a journey's track geometry holds it. */
    static float[] point(double lon, double lat) {
        return new float[] {(float) lon, (float) lat};
    }

    static long chains(TrackNetwork network, TrackNetwork.Kind kind) {
        return IntStream.range(0, network.chainCount()).filter(chain -> network.kind(chain) == kind).count();
    }

    /** Nodes as {lat, lon}, then rail pieces as pairs of node indices. */
    static TrackNetwork network(double[][] vertices, int... edgeEnds) {
        return network(vertices, new int[][] {edgeEnds});
    }

    /** Nodes as {lat, lon}, then the pieces of each kind in TrackNetwork.Kind's order, each as pairs of node indices. */
    static TrackNetwork network(double[][] vertices, int[]... edgeEndsByKind) {
        return new TrackNetwork(track(vertices, edgeEndsByKind));
    }

    private static TrackNetwork.Track track(double[][] vertices, int[]... edgeEndsByKind) {
        int[] latE7 = new int[vertices.length];
        int[] lonE7 = new int[vertices.length];
        for (int v = 0; v < vertices.length; v++) {
            latE7[v] = (int) Math.round(vertices[v][0] * TrackNetwork.E7);
            lonE7[v] = (int) Math.round(vertices[v][1] * TrackNetwork.E7);
        }
        return TrackNetwork.of(latE7, lonE7,
                Arrays.stream(edgeEndsByKind).map(TrackTestNetworks::edges).toArray(long[][]::new));
    }

    private static long[] edges(int[] edgeEnds) {
        long[] edges = new long[edgeEnds.length / 2];
        for (int e = 0; e < edges.length; e++) {
            edges[e] = (long) edgeEnds[2 * e] << Integer.SIZE | edgeEnds[2 * e + 1];
        }
        return edges;
    }
}
