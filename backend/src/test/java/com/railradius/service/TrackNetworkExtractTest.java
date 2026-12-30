package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static com.railradius.service.OsmPbfTestFiles.DATA_BLOB;
import static com.railradius.service.OsmPbfTestFiles.HEADER_BLOB;
import static com.railradius.service.OsmPbfTestFiles.block;
import static com.railradius.service.OsmPbfTestFiles.concat;
import static com.railradius.service.OsmPbfTestFiles.dense;
import static com.railradius.service.OsmPbfTestFiles.sortedHeader;
import static com.railradius.service.OsmPbfTestFiles.way;
import static com.railradius.service.OsmPbfTestFiles.zlibBlob;
import static com.railradius.service.TrackTestNetworks.at;
import static com.railradius.service.TrackTestNetworks.chains;
import static com.railradius.service.TrackTestNetworks.routed;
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
        TrackNetwork network = network(extract("a.osm.pbf"));

        assertThat(network.pointCount())
                .as("nodes 1, 2 and 3 of the rail way, 6 of the light rail way, not 7 of its siding").isEqualTo(4);
        assertThat(network.chainCount()).as("the rail way, and the light rail way from its end").isEqualTo(2);
        assertThat(chains(network, TrackNetwork.Kind.LIGHT_RAIL)).isEqualTo(1);
        assertThat(routed(network, 48.0, 16.0, 48.0, 16.1))
                .containsExactly(at(48.0, 16.0), at(48.03, 16.05), at(48.0, 16.1));
    }

    @Test
    void lightRailCarriesTheRouteOnFromTheRail() throws IOException {
        TrackNetwork network = network(extract("a.osm.pbf"));

        assertThat(routed(network, 48.0, 16.0, 48.0, 16.2))
                .containsExactly(at(48.0, 16.0), at(48.03, 16.05), at(48.0, 16.1), at(48.0, 16.2));
    }

    @Test
    void tramSubwayAndAMainLineUnderConstructionAreRunningTrackOfTheirKind() throws IOException {
        TrackNetwork network = network(otherKindsExtract());

        assertThat(network.pointCount())
                .as("nodes 1 to 4, not 5 of the construction without usage nor 6 and 7 of the tram siding")
                .isEqualTo(4);
        assertThat(IntStream.range(0, network.chainCount()).mapToObj(network::kind))
                .containsExactlyInAnyOrder(TrackNetwork.Kind.TRAM, TrackNetwork.Kind.SUBWAY,
                        TrackNetwork.Kind.CONSTRUCTION);
    }

    // As between Wyszków and Ostrołęka, where trains run while the line is rebuilt (#358)
    @Test
    void aMainLineUnderConstructionThatNamesNoKindIsTakenButNoNewMetroLine() throws IOException {
        byte[] nodes = dense(new long[] {1, 2, 3},
                new long[] {480_000_000, 480_000_000, 480_000_000},
                new long[] {160_000_000, 161_000_000, 162_000_000});
        byte[] ways = concat(
                way(10, new int[] {RAILWAY, USAGE}, new int[] {CONSTRUCTION, MAIN}, 1, 2),
                way(11, new int[] {RAILWAY, CONSTRUCTION, USAGE}, new int[] {CONSTRUCTION, SUBWAY, MAIN}, 2, 3));

        TrackNetwork network = network(write("unnamed.osm.pbf", nodes, ways));

        assertThat(network.pointCount()).as("nodes 1 and 2, not 3 of the metro line").isEqualTo(2);
        assertThat(network.kind(0)).isEqualTo(TrackNetwork.Kind.CONSTRUCTION);
    }

    @Test
    void trackInTwoExtractsIsOneTrack() throws IOException {
        TrackNetwork network = network(extract("a.osm.pbf"), extract("b.osm.pbf"));

        assertThat(network.pointCount()).isEqualTo(4);
        assertThat(network.chainCount()).isEqualTo(2);
    }

    @Test
    void ofAnExtractWithRegionsOnlyTheWaysThatTouchOneAreTakenButWhole() throws IOException {
        // The box holds nodes 1 and 2 of the bent rail way 1-2-3 but not its end 3, where the light rail way starts
        Path regions = Files.writeString(tempDir.resolve("regions.txt"),
                "# comment\nbend 15.9,47.9,16.05,48.5\nfar 100,10,101,11\n");
        Path extract = extract("planet.osm.pbf");

        TrackNetwork network = new TrackNetwork(TrackNetworkExtract.extract(
                List.of(TrackNetworkExtract.Source.of(extract + "@" + regions))));

        assertThat(network.chainCount()).as("not the light rail way").isEqualTo(1);
        assertThat(network.pointCount()).as("nodes 1, 2 and 3").isEqualTo(3);
    }

    @Test
    void writingTheNetworkRecordsFromWhichExtractsItWasBuilt() throws IOException {
        Path file = tempDir.resolve("rail-tracks.bin");

        TrackNetworkExtract.main(new String[] {file.toString(), extract("a.osm.pbf").toString(),
            extract("b.osm.pbf").toString()});

        assertThat(TrackNetwork.read(file).chainCount()).isEqualTo(2);
        BuildInfo info = BuildInfo.read(BuildInfo.fileOf(file)).orElseThrow();
        assertThat(info.inputs()).containsExactly("a.osm.pbf", "b.osm.pbf");
        try (BinaryBlocks.Reader in = new BinaryBlocks.Reader(file, TrackNetwork.FORMAT_VERSION)) {
            assertThat(info.isOf(in.hash())).isTrue();
        }
    }

    @Test
    void theNetworkIsBuiltAgainOnlyFromOtherExtracts() throws IOException {
        Path file = tempDir.resolve("rail-tracks.bin");
        Path extract = extract("a.osm.pbf");
        TrackNetworkExtract.main(new String[] {file.toString(), extract.toString()});
        FileTime built = FileTime.from(Instant.EPOCH);
        Files.setLastModifiedTime(file, built);

        TrackNetworkExtract.main(new String[] {file.toString(), extract("a.osm.pbf").toString()});
        assertThat(Files.getLastModifiedTime(file)).isEqualTo(built);

        Files.move(otherKindsExtract(), extract, StandardCopyOption.REPLACE_EXISTING);
        TrackNetworkExtract.main(new String[] {file.toString(), extract.toString()});
        assertThat(TrackNetwork.read(file).chainCount()).isEqualTo(3);
    }

    private static TrackNetwork network(Path... extracts) throws IOException {
        return new TrackNetwork(TrackNetworkExtract.extract(Arrays.stream(extracts)
                .map(extract -> TrackNetworkExtract.Source.of(extract.toString())).toList()));
    }

    /**
     * An OSM header block, then the data: nodes 1-3 on a rail way that bends, nodes 4 and 5 on a road and an
     * abandoned railway, node 6 on a light rail way on from node 3, node 7 on a light rail siding from node 6, and a
     * rail way to a node the extract lacks.
     */
    private Path extract(String name) throws IOException {
        byte[] nodes = dense(new long[] {1, 2, 3, 4, 5, 6, 7},
                new long[] {480_000_000, 480_300_000, 480_000_000, 481_000_000, 482_000_000, 480_000_000,
                    480_000_000},
                new long[] {160_000_000, 160_500_000, 161_000_000, 160_000_000, 160_000_000, 162_000_000,
                    163_000_000});
        byte[] ways = concat(
                way(10, RAILWAY, RAIL, 1, 2, 3),
                way(11, HIGHWAY, PRIMARY, 3, 4),
                way(12, RAILWAY, ABANDONED, 4, 5),
                way(13, RAILWAY, RAIL, 3, MISSING_NODE),
                way(14, RAILWAY, LIGHT_RAIL, 3, 6),
                way(15, new int[] {RAILWAY, SERVICE}, new int[] {LIGHT_RAIL, SIDING}, 6, 7));
        return write(name, nodes, ways);
    }

    /**
     * Along 48° N from 16.0° E every 0.1°: a tram way over nodes 1-2, a subway way 2-3, a main line under
     * construction 3-4, a construction 4-5 without usage; north of them a tram siding over nodes 6-7.
     */
    private Path otherKindsExtract() throws IOException {
        byte[] nodes = dense(new long[] {1, 2, 3, 4, 5, 6, 7},
                new long[] {480_000_000, 480_000_000, 480_000_000, 480_000_000, 480_000_000, 481_000_000,
                    481_000_000},
                new long[] {160_000_000, 161_000_000, 162_000_000, 163_000_000, 164_000_000, 160_000_000,
                    161_000_000});
        byte[] ways = concat(
                way(10, RAILWAY, TRAM, 1, 2),
                way(11, RAILWAY, SUBWAY, 2, 3),
                way(12, new int[] {RAILWAY, CONSTRUCTION, USAGE}, new int[] {CONSTRUCTION, RAIL, MAIN}, 3, 4),
                way(13, new int[] {RAILWAY, CONSTRUCTION}, new int[] {CONSTRUCTION, RAIL}, 4, 5),
                way(14, new int[] {RAILWAY, SERVICE}, new int[] {TRAM, SIDING}, 6, 7));
        return write("other.osm.pbf", nodes, ways);
    }

    private Path write(String name, byte[] nodes, byte[] ways) throws IOException {
        return OsmPbfTestFiles.write(tempDir.resolve(name), zlibBlob(HEADER_BLOB, sortedHeader()),
                zlibBlob(DATA_BLOB, block(STRINGS, nodes)), zlibBlob(DATA_BLOB, block(STRINGS, ways)));
    }
}
