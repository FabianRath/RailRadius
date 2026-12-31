package com.railradius.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class PackedTimetablesTest {

    @TempDir
    Path tempDir;

    private final NativeEngine engine = GtfsTestFixtures.nativeEngine();

    @Test
    void offersAnUpdateFromEachOfTheLastFourVersionsThatMakesTheNewFile() throws IOException {
        Path versions = tempDir.resolve("versions");
        PackedTimetables packing = new PackedTimetables(engine, versions, tempDir.resolve("out"));
        List<Path> files = new ArrayList<>();
        PackedTimetables.Made made = null;
        List<List<String>> feeds = List.of(List.of("alpha"), List.of("alpha", "beta"), List.of("beta"),
                List.of("beta", "gamma"), List.of("alpha", "gamma"), List.of("alpha", "beta", "gamma"));
        for (int i = 0; i < feeds.size(); i++) {
            files.add(europeFile("v" + i, feeds.get(i)));
            made = packing.make("europe", "000" + i, files.get(i), (int) GtfsTestFixtures.TODAY.toEpochDay());
            packing.store("europe", "000" + i, files.get(i));
            // Later than the one before also on a coarse clock
            Files.setLastModifiedTime(versions.resolve("europe-000" + i + ".bin.gz"), FileTime.fromMillis(i * 1000L));
        }

        assertThat(filesIn(versions)).hasSize(4);
        // Else MODELS_VERSION here is not the engine's
        assertThat(PackedTimetables.isReadable(made.packed().file(), PackedTimetables.PACKED_SUFFIX)).isTrue();
        assertThat(PackedTimetables.isReadable(made.updates().getFirst().file(), PackedTimetables.UPDATE_SUFFIX))
                .isTrue();
        // A browser applies each to what it kept: the file as the quick one unpacks, and gets the new one so
        Path newest = canonical(files.getLast());
        long half = made.packed().sizeBytes() / 2;
        for (PackedTimetables.Update update : made.updates()) {
            int from = Integer.parseInt(update.from());
            assertThat(from).isBetween(1, 4);
            assertThat(update.sizeBytes()).isEqualTo(Files.size(update.file())).isLessThanOrEqualTo(half);
            Path applied = tempDir.resolve("applied-" + from + ".bin");
            engine.applyUpdate(canonical(files.get(from)), update.file(), applied);
            assertThat(applied).hasSameBinaryContentAs(newest);
        }
    }

    @Test
    void aVersionServedAgainIsKeptThoughItWasTheOldest() throws IOException {
        Path versions = tempDir.resolve("versions");
        PackedTimetables packing = new PackedTimetables(engine, versions, tempDir.resolve("out"));
        Path file = europeFile("one", List.of("alpha", "beta"));
        for (int i = 0; i < 4; i++) {
            packing.store("europe", "000" + i, file);
            // Long ago, and each later than the one before
            Files.setLastModifiedTime(versions.resolve("europe-000" + i + ".bin.gz"), FileTime.fromMillis(i * 1000L));
        }

        // A rollback to the oldest, then new data
        packing.store("europe", "0000", file);
        packing.store("europe", "0004", file);

        assertThat(filesIn(versions)).extracting(kept -> kept.getFileName().toString())
                .containsExactlyInAnyOrder("europe-0000.bin.gz", "europe-0002.bin.gz", "europe-0003.bin.gz",
                        "europe-0004.bin.gz");
    }

    @Test
    void theSameVersionAgainGetsNoUpdateFromItself() throws IOException {
        PackedTimetables packing = new PackedTimetables(engine, tempDir.resolve("versions"), tempDir.resolve("out"));
        Path file = europeFile("same", List.of("alpha", "beta"));
        int today = (int) GtfsTestFixtures.TODAY.toEpochDay();
        packing.make("europe", "0001", file, today);
        packing.store("europe", "0001", file);

        assertThat(packing.make("europe", "0001", file, today).updates()).isEmpty();
    }

    @Test
    void leavesOutTheUpdateFromAFileOfAnotherFormat() throws IOException {
        Path versions = tempDir.resolve("versions");
        PackedTimetables packing = new PackedTimetables(engine, versions, tempDir.resolve("out"));
        Path file = europeFile("new", List.of("alpha", "beta"));
        Files.createDirectories(versions);
        try (OutputStream out = new GZIPOutputStream(
                Files.newOutputStream(versions.resolve("europe-0000.bin.gz")))) {
            out.write("another format".getBytes(StandardCharsets.UTF_8));
        }

        assertThat(packing.make("europe", "0001", file, (int) GtfsTestFixtures.TODAY.toEpochDay()).updates())
                .isEmpty();
    }

    private Path canonical(Path file) {
        Path quick = file.resolveSibling(file.getFileName() + ".quick");
        Path unpacked = file.resolveSibling(file.getFileName() + ".canonical");
        engine.pack(file, quick);
        engine.unpack(quick, unpacked);
        return unpacked;
    }

    private Path europeFile(String name, List<String> feeds) throws IOException {
        TransitGraph graph = GtfsTestFixtures.load(tempDir.resolve(name), feeds.toArray(String[]::new));
        Path file = tempDir.resolve(name + ".bin");
        StoreRegion region = StoreRegion.of(graph.served()).getFirst();
        BrowserDataFile.write(graph.served(), region,
                StoreRegion.feedsByRegion(graph.served(), List.of(region)).get(region), file);
        return file;
    }

    private static List<Path> filesIn(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.toList();
        }
    }
}
