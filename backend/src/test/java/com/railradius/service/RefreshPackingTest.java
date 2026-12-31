package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** The packed timetables as the data refresh makes them and the app takes them. */
class RefreshPackingTest {

    @TempDir
    Path tempDir;

    @Test
    void theAppOffersWhatTheRefreshMadeWithAnUpdateFromTheVersionThatWasServed() throws IOException {
        Store served = store("served", "alpha", "beta");
        Store built = store("built", "alpha", "beta", "gamma");

        pack(served, built);

        BrowserDataStore.Published before = published("before", served, missing());
        BrowserDataStore.Published after = published("after", built, bundleOf(built));
        assertThat(after.packed()).isNotNull();
        assertThat(after.packed().updates()).extracting(PackedTimetables.Update::from)
                .containsExactly(before.version());
        Path unpacked = tempDir.resolve("unpacked.bin");
        GtfsTestFixtures.nativeEngine().unpackSmall(after.packed().packed().file(), unpacked);
        assertThat(BrowserDataReader.read(unpacked).stations())
                .isEqualTo(BrowserDataStoreTest.read(after).stations());
    }

    @Test
    void keepsOnlyTheVersionsOfStoresThatWereServed() throws IOException {
        Store served = store("served", "alpha", "beta");

        pack(served, store("held", "beta", "gamma"));
        pack(served, store("next", "alpha", "gamma"));

        assertThat(filesIn(tempDir.resolve("refresh/served-versions")))
                .containsExactly("other-" + published("before", served, missing()).version() + ".bin.gz");
    }

    @Test
    void packsWithoutUpdatesWithoutAServedStore() throws IOException {
        Store built = store("built", "alpha", "beta");

        pack(new Store(tempDir.resolve("none/gtfs-store.bin"), null), built);

        assertThat(published("after", built, bundleOf(built)).packed().updates()).isEmpty();
        // Nothing left of the work
        assertThat(filesIn(built.file().getParent())).noneMatch(name -> name.startsWith("packing-"));
    }

    // The app serves a store for a week or more, and starts anew on any day of it
    @Test
    void theAppOffersThemOnLaterDaysToo() throws IOException {
        Store built = store("built", "alpha", "beta");
        pack(new Store(tempDir.resolve("none/gtfs-store.bin"), null), built);
        TransitGraph later = TransitGraph.withToday(GtfsTestFixtures.TODAY.plusDays(20));
        later.serve(new BinaryCacheStore(built.file().toString()).load().orElseThrow());

        assertThat(published("later", new Store(built.file(), later), bundleOf(built)).packed()).isNotNull();
    }

    @Test
    void theAppOffersNoPackedFileWithoutOneThatFitsAndMakesNone() throws IOException {
        Store served = store("served", "alpha", "beta");
        Store built = store("built", "alpha", "beta", "gamma");
        pack(served, built);

        // None with the store, and one of another store
        assertThat(published("without", built, missing()).packed()).isNull();
        assertThat(published("other", served, bundleOf(built)).packed()).isNull();
        assertThat(tempDir.resolve("other/browser-data/versions")).doesNotExist();
    }

    @Test
    void theAppOffersNoPackedFileOfAnotherFormat() throws IOException {
        Store built = store("built", "alpha", "beta");
        String version = published("before", built, missing()).version();
        Path bundle = tempDir.resolve("other-format.zip");
        try (OutputStream file = Files.newOutputStream(bundle); ZipOutputStream zip = new ZipOutputStream(file)) {
            zip.putNextEntry(new ZipEntry("other." + version + ".pack"));
            zip.write("RRPK of models yet to come".getBytes(StandardCharsets.UTF_8));
        }

        assertThat(published("after", built, bundle).packed()).isNull();
    }

    /** A store file and the graph the app serves from it. */
    private record Store(Path file, TransitGraph graph) {}

    private Store store(String name, String... feeds) throws IOException {
        Path directory = tempDir.resolve(name);
        TransitGraph graph = GtfsTestFixtures.load(directory, feeds);
        return new Store(Path.of(GtfsTestFixtures.binaryCacheStore(directory).path()), graph);
    }

    private void pack(Store served, Store built) throws IOException {
        Path refresh = Files.createDirectories(tempDir.resolve("refresh"));
        new RefreshPacking(GtfsTestFixtures.nativeEngine(), refresh)
                .pack(served.file(), built.file(), GtfsTestFixtures.TODAY);
    }

    private BrowserDataStore.Published published(String name, Store store, Path bundle) throws IOException {
        BrowserDataStore data = GtfsTestFixtures.browserDataStore(tempDir.resolve(name), store.graph(), bundle, false);
        data.buildServed();
        return data.current().getFirst();
    }

    private Path missing() {
        return tempDir.resolve("no-bundle.zip");
    }

    private static Path bundleOf(Store store) {
        return store.file().resolveSibling(PackedBundle.FILE_NAME);
    }

    private static List<String> filesIn(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString()).toList();
        }
    }
}
