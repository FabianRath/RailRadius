package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import java.util.zip.Deflater;

import static com.railradius.service.TrackTestNetworks.at;
import static com.railradius.service.TrackTestNetworks.positions;
import static org.assertj.core.api.Assertions.assertThat;

class TrackNetworkExtractTest {

    // String table of the test block; index 0 is empty by the format's convention
    private static final List<String> STRINGS = List.of("", "railway", "rail", "highway", "primary", "abandoned",
            "light_rail", "service", "siding", "tram", "subway", "construction", "usage", "main");
    private static final int RAILWAY = 1, RAIL = 2, HIGHWAY = 3, PRIMARY = 4, ABANDONED = 5;
    private static final int LIGHT_RAIL = 6, SERVICE = 7, SIDING = 8;
    private static final int TRAM = 9, SUBWAY = 10, CONSTRUCTION = 11, USAGE = 12, MAIN = 13;
    private static final long MISSING_NODE = 99;

    @TempDir
    Path tempDir;

    @Test
    void onlyTheRunningTrackBecomesTheNetwork() throws IOException {
        TrackNetwork network = TrackNetworkExtract.extract(List.of(extract("a.osm.pbf")));

        assertThat(network.pointCount())
                .as("nodes 1, 2 and 3 of the rail way, 6 of the light rail way, not 7 of its siding").isEqualTo(4);
        assertThat(network.chainCount()).as("the rail way, and the light rail way from its end").isEqualTo(2);
        assertThat(IntStream.range(0, network.chainCount()).filter(c -> network.kind(c) == TrackNetwork.Kind.LIGHT_RAIL).count()).isEqualTo(1);
        assertThat(positions(network, TrackRoutes.route(network, 48.0, 16.0, 48.0, 16.1)))
                .containsExactly(at(48.0, 16.0), at(48.03, 16.05), at(48.0, 16.1));
    }

    @Test
    void lightRailCarriesTheRouteOnFromTheRail() throws IOException {
        TrackNetwork network = TrackNetworkExtract.extract(List.of(extract("a.osm.pbf")));

        assertThat(positions(network, TrackRoutes.route(network, 48.0, 16.0, 48.0, 16.2)))
                .containsExactly(at(48.0, 16.0), at(48.03, 16.05), at(48.0, 16.1), at(48.0, 16.2));
    }

    @Test
    void tramSubwayAndAMainLineUnderConstructionAreRunningTrackOfTheirKind() throws IOException {
        TrackNetwork network = TrackNetworkExtract.extract(List.of(otherKindsExtract()));

        assertThat(network.pointCount())
                .as("nodes 1 to 4, not 5 of the construction without usage nor 6 and 7 of the tram siding")
                .isEqualTo(4);
        assertThat(IntStream.range(0, network.chainCount()).mapToObj(network::kind))
                .containsExactlyInAnyOrder(TrackNetwork.Kind.TRAM, TrackNetwork.Kind.SUBWAY,
                        TrackNetwork.Kind.CONSTRUCTION);
    }

    @Test
    void trackInTwoExtractsIsOneTrack() throws IOException {
        TrackNetwork network = TrackNetworkExtract.extract(List.of(extract("a.osm.pbf"), extract("b.osm.pbf")));

        assertThat(network.pointCount()).isEqualTo(4);
        assertThat(network.chainCount()).isEqualTo(2);
    }

    /**
     * An OSM header block, then one data block: nodes 1-3 on a rail way that bends, nodes 4 and 5 on a road and an
     * abandoned railway, node 6 on a light rail way on from node 3, node 7 on a light rail siding from node 6, and a
     * rail way to a node the extract lacks.
     */
    private Path extract(String name) throws IOException {
        return write(name, mainBlock());
    }

    private byte[] mainBlock() {
        byte[] nodes = message(2, dense(new long[] {1, 2, 3, 4, 5, 6, 7},
                new long[] {480_000_000, 480_300_000, 480_000_000, 481_000_000, 482_000_000, 480_000_000,
                    480_000_000},
                new long[] {160_000_000, 160_500_000, 161_000_000, 160_000_000, 160_000_000, 162_000_000,
                    163_000_000}));
        byte[] ways = concat(
                message(3, way(10, RAILWAY, RAIL, 1, 2, 3)),
                message(3, way(11, HIGHWAY, PRIMARY, 3, 4)),
                message(3, way(12, RAILWAY, ABANDONED, 4, 5)),
                message(3, way(13, RAILWAY, RAIL, 3, MISSING_NODE)),
                message(3, way(14, RAILWAY, LIGHT_RAIL, 3, 6)),
                message(3, way(15, new int[] {RAILWAY, SERVICE}, new int[] {LIGHT_RAIL, SIDING}, 6, 7)));
        return block(nodes, ways);
    }

    /**
     * Along 48° N from 16.0° E every 0.1°: a tram way over nodes 1-2, a subway way 2-3, a main line under
     * construction 3-4, a construction 4-5 without usage; north of them a tram siding over nodes 6-7.
     */
    private Path otherKindsExtract() throws IOException {
        byte[] nodes = message(2, dense(new long[] {1, 2, 3, 4, 5, 6, 7},
                new long[] {480_000_000, 480_000_000, 480_000_000, 480_000_000, 480_000_000, 481_000_000,
                    481_000_000},
                new long[] {160_000_000, 161_000_000, 162_000_000, 163_000_000, 164_000_000, 160_000_000,
                    161_000_000}));
        byte[] ways = concat(
                message(3, way(10, RAILWAY, TRAM, 1, 2)),
                message(3, way(11, RAILWAY, SUBWAY, 2, 3)),
                message(3, way(12, new int[] {RAILWAY, CONSTRUCTION, USAGE}, new int[] {CONSTRUCTION, RAIL, MAIN},
                        3, 4)),
                message(3, way(13, new int[] {RAILWAY, CONSTRUCTION}, new int[] {CONSTRUCTION, RAIL}, 4, 5)),
                message(3, way(14, new int[] {RAILWAY, SERVICE}, new int[] {TRAM, SIDING}, 6, 7)));
        return write("other.osm.pbf", block(nodes, ways));
    }

    private static byte[] block(byte[] nodes, byte[] ways) {
        byte[] strings = concat(STRINGS.stream().map(s -> bytesField(1, s.getBytes(StandardCharsets.UTF_8)))
                .toArray(byte[][]::new));
        return concat(message(1, strings), message(2, nodes), message(2, ways));
    }

    private Path write(String name, byte[] block) throws IOException {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        writeBlob(file, "OSMHeader", new byte[0]);
        writeBlob(file, "OSMData", block);
        Path path = tempDir.resolve(name);
        Files.write(path, file.toByteArray());
        return path;
    }

    private static byte[] dense(long[] ids, long[] latsE7, long[] lonsE7) {
        return concat(bytesField(1, deltas(ids)), bytesField(8, deltas(latsE7)), bytesField(9, deltas(lonsE7)));
    }

    private static byte[] way(long id, int key, int value, long... refs) {
        return way(id, new int[] {key}, new int[] {value}, refs);
    }

    private static byte[] way(long id, int[] keys, int[] values, long... refs) {
        return concat(varintField(1, id), bytesField(2, packed(keys)), bytesField(3, packed(values)),
                bytesField(8, deltas(refs)));
    }

    private static byte[] packed(int[] values) {
        return concat(Arrays.stream(values).mapToObj(v -> varint(v)).toArray(byte[][]::new));
    }

    private static void writeBlob(ByteArrayOutputStream file, String type, byte[] data) throws IOException {
        Deflater deflater = new Deflater();
        deflater.setInput(data);
        deflater.finish();
        byte[] zlib = new byte[data.length + 64];
        int zlibLength = deflater.deflate(zlib);
        deflater.end();
        byte[] blob = concat(varintField(2, data.length), bytesField(3, Arrays.copyOf(zlib, zlibLength)));
        byte[] header = concat(bytesField(1, type.getBytes(StandardCharsets.UTF_8)), varintField(3, blob.length));
        DataOutputStream out = new DataOutputStream(file);
        out.writeInt(header.length);
        out.write(header);
        out.write(blob);
    }

    /** A packed list of signed, delta-coded values. */
    private static byte[] deltas(long[] values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long previous = 0;
        for (long value : values) {
            long delta = value - previous;
            out.writeBytes(varint((delta << 1) ^ (delta >> 63)));
            previous = value;
        }
        return out.toByteArray();
    }

    private static byte[] message(int field, byte[] content) {
        return bytesField(field, content);
    }

    private static byte[] bytesField(int field, byte[] content) {
        return concat(varint((long) field << 3 | 2), varint(content.length), content);
    }

    private static byte[] varintField(int field, long value) {
        return concat(varint((long) field << 3), varint(value));
    }

    private static byte[] varint(long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while ((value & ~0x7fL) != 0) {
            out.write((int) (value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }
}
