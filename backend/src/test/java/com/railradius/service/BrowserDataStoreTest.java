package com.railradius.service;

import com.railradius.util.ContentVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static com.railradius.service.Eventually.awaitQuietly;
import static org.assertj.core.api.Assertions.assertThat;

class BrowserDataStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void publishesTheGzippedFileOfEachRegionUnderItsVersion() throws IOException {
        TransitGraph graph = GtfsTestFixtures.loadWithWorldBorders(tempDir.resolve("load"), "alpha", "beta",
                "testamerica");
        BrowserDataStore store = GtfsTestFixtures.browserDataStore(tempDir, graph);

        store.buildServed();

        List<BrowserDataStore.Published> published = store.current();
        assertThat(published).extracting(BrowserDataStore.Published::region)
                .containsExactly("europe", "north-america");
        int stations = 0;
        for (BrowserDataStore.Published region : published) {
            assertThat(region.version()).matches("[0-9a-f]{16}");
            assertThat(region.file().getFileName().toString()).contains(region.version());
            assertThat(region.sizeBytes()).isEqualTo(Files.size(region.file()));
            stations += read(region).stations().size();
        }
        assertThat(stations).isEqualTo(graph.served().store().stations().size());
        assertThat(published.getLast().bounds()).containsExactly(-75.182, 39.9566, -73.9935, 40.7506);
    }

    @Test
    void writesABrotliFileBesideTheGzippedOneWithTheTool() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "alpha", "beta");
        Path directory = tempDir.resolve("browser-data");
        BrowserDataStore store = new BrowserDataStore(graph, directory, GtfsTestFixtures.nativeEngine(),
                BrotliToolTest.fake("copy", Duration.ofMinutes(1)), tempDir.resolve(PackedBundle.FILE_NAME), true);
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("browser-data-0000000000000000.bin.br"), "of an earlier graph");

        store.buildServed();

        BrowserDataStore.Published published = store.current().getFirst();
        Path brotli = published.brotliFile().orElseThrow();
        try (InputStream in = new GZIPInputStream(Files.newInputStream(published.file()))) {
            assertThat(brotli).hasBinaryContent(in.readAllBytes());
        }
        assertThat(filesIn(directory)).containsExactlyInAnyOrder(published.file(), brotli,
                published.packed().packed().file(), directory.resolve("versions"));
    }

    @Test
    void addsAPackedFileThatUnpacksToTheSameAsTheQuickOne() throws IOException {
        TransitGraph graph = GtfsTestFixtures.loadWithWorldBorders(tempDir.resolve("load"), "alpha", "beta",
                "testamerica");
        BrowserDataStore store = GtfsTestFixtures.browserDataStore(tempDir, graph);

        store.buildServed();

        for (BrowserDataStore.Published published : store.current()) {
            PackedTimetables.Packed packed = published.packed().packed();
            assertThat(packed.version()).isEqualTo(ContentVersion.of(Files.readAllBytes(packed.file())));
            assertThat(packed.sizeBytes()).isEqualTo(Files.size(packed.file()));
            Path unpacked = tempDir.resolve(published.region() + ".bin");
            GtfsTestFixtures.nativeEngine().unpackSmall(packed.file(), unpacked);
            assertThat(BrowserDataReader.read(unpacked).stations()).isEqualTo(read(published).stations());
        }
    }

    @Test
    void theSameDataGetsTheSameVersion() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "alpha", "beta");
        BrowserDataStore store = GtfsTestFixtures.browserDataStore(tempDir, graph);

        store.buildServed();
        String first = store.current().getFirst().version();
        store.buildServed();

        assertThat(store.current().getFirst().version()).isEqualTo(first);
    }

    @Test
    void publishesNothingOnceAnotherGraphIsServed() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "alpha", "beta");
        BrowserDataStore store = GtfsTestFixtures.browserDataStore(tempDir, graph);
        store.buildServed();

        GtfsTestFixtures.dataService(tempDir.resolve("reload"), graph, "zeta").loadFromFiles();

        assertThat(store.current()).isEmpty();
    }

    @Test
    void keepsOnlyTheFileOfTheLatestGraph() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "alpha", "beta");
        BrowserDataStore store = GtfsTestFixtures.browserDataStore(tempDir, graph);
        store.buildServed();
        GtfsTestFixtures.dataService(tempDir.resolve("reload"), graph, "zeta").loadFromFiles();

        store.buildServed();

        BrowserDataStore.Published published = store.current().getFirst();
        assertThat(store.current()).hasSize(1);
        List<Path> current = new ArrayList<>(published.packed().files().toList());
        current.add(published.file());
        current.add(published.file().resolveSibling("versions"));
        assertThat(filesIn(published.file().getParent())).containsExactlyInAnyOrderElementsOf(current);
    }

    /** The published file, unzipped and read. */
    static BrowserDataReader.BrowserData read(BrowserDataStore.Published published) throws IOException {
        Path unzipped = Files.createTempFile(published.file().getParent(), "unzipped", ".bin");
        try (InputStream in = new GZIPInputStream(Files.newInputStream(published.file()))) {
            Files.copy(in, unzipped, StandardCopyOption.REPLACE_EXISTING);
            Path unpacked = unzipped.resolveSibling(unzipped.getFileName() + ".unpacked");
            GtfsTestFixtures.nativeEngine().unpack(unzipped, unpacked);
            return BrowserDataReader.read(unpacked);
        } finally {
            Files.delete(unzipped);
        }
    }

    private static List<Path> filesIn(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.toList();
        }
    }

    // The first build has seen its graph still served, and a load serves another one before it publishes
    @Test
    void aBuildThatEndsLateDoesNotTakeOverFromALaterOne() throws Exception {
        GtfsTestFixtures.load(tempDir.resolve("load"), "alpha");
        BinaryCacheStore.BinaryCacheData data =
                GtfsTestFixtures.binaryCacheStore(tempDir.resolve("load")).load().orElseThrow();
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch publish = new CountDownLatch(1);
        AtomicInteger firstBuildLooks = new AtomicInteger();
        TransitGraph graph = new TransitGraph() {
            @Override
            ServedGraph served() {
                ServedGraph served = super.served();
                if ("first".equals(Thread.currentThread().getName()) && firstBuildLooks.incrementAndGet() == 2) {
                    checked.countDown();
                    awaitQuietly(publish);
                }
                return served;
            }
        };
        graph.serve(data);
        BrowserDataStore store = GtfsTestFixtures.browserDataStore(tempDir, graph);
        Thread first = Thread.ofPlatform().name("first").start(store::buildServed);
        awaitQuietly(checked);
        graph.serve(data);
        Thread second = Thread.ofPlatform().start(store::buildServed);
        while (second.isAlive() && second.getState() != Thread.State.BLOCKED) Thread.sleep(10);

        publish.countDown();
        first.join();
        second.join();

        assertThat(store.current()).isNotEmpty();
    }

    @Test
    void aBuildDeletesThePartFilesOfAKilledOne() throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve("load"), "alpha");
        BrowserDataStore store = GtfsTestFixtures.browserDataStore(tempDir, graph);
        store.buildServed();
        Path left = Files.createFile(
                store.current().getFirst().file().resolveSibling("browser-data-1.bin.gz.part"));

        store.buildServed();

        assertThat(left).doesNotExist();
    }
}
