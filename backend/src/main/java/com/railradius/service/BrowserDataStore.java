package com.railradius.service;

import com.railradius.service.VersionedGzipFiles.VersionedFile;
import com.railradius.util.PartFiles;
import com.railradius.util.Step;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The quick file (#485) of each region of the served graph's {@link BrowserDataFile} (#9, #258), gzipped and, where the
 * server has the tool, in Brotli too, built after each serve off the caller's thread. Each file's version is a hash of the gzipped file, so it changes exactly when the region's data or
 * the format does and a browser can cache it for good. They are published only while the graph they were built from is
 * still served: after a reload, nothing is published until all the new graph's files are ready, so a browser never
 * searches on data the server no longer has.
 * <p>
 * The packed files and updates (#486) come with the store, as the data refresh made them ({@link PackedBundle}): those
 * that don't fit the served versions are not offered. Only where {@code pack-at-load} says so, as for the small data of
 * development, are they made here.
 * A separate bean so that {@code @Async} goes through Spring's proxy.
 */
@Component
@Slf4j
public class BrowserDataStore {

    private static final String FILE_PREFIX = "browser-data-";
    private static final String FILE_SUFFIX = ".bin";
    private static final String GZIP_SUFFIX = ".gz";
    private static final String BROTLI_SUFFIX = ".br";
    private static final String FILES = FILE_PREFIX + "*{" + FILE_SUFFIX + ".gz," + FILE_SUFFIX + ".br,"
            + PackedTimetables.PACKED_SUFFIX + "," + PackedTimetables.UPDATE_SUFFIX + "}";
    // Under the directory: the unpacked files of earlier versions, which updates start from
    private static final String VERSIONS = "versions";
    // At quality 11 Europe's file takes about half a minute
    private static final Duration BROTLI_TIMEOUT = Duration.ofMinutes(5);

    /**
     * A built file: its region's name, version, where it is, its gzipped size, the region's west, south, east and
     * north (null without coordinates) and its packed file with its updates (#486), null until those are made.
     */
    public record Published(String region, String version, Path file, long sizeBytes, double[] bounds,
                            PackedTimetables.Made packed) {

        private Published with(PackedTimetables.Made made) {
            return new Published(region, version, file, sizeBytes, bounds, made);
        }

        /** The same content in Brotli, once it is written; not where the server lacks the tool. */
        public Optional<Path> brotliFile() {
            return Optional.of(brotliPath()).filter(Files::exists);
        }

        private Path brotliPath() {
            String gzipped = file.getFileName().toString();
            return file.resolveSibling(gzipped.substring(0, gzipped.length() - GZIP_SUFFIX.length()) + BROTLI_SUFFIX);
        }
    }

    /** The served graph a version's file was built from, and the region of the graph it holds. */
    record ServedRegion(ServedGraph served, StoreRegion region) {}

    private record BuiltRegion(StoreRegion region, Published published) {}

    // The source weakly, so that a replaced graph can go before the next files are built
    private record Built(WeakReference<ServedGraph> source, List<BuiltRegion> regions) {}

    private final TransitGraph graph;
    private final Path directory;
    private final NativeEngine engine;
    private final BrotliTool brotli;
    private final Path bundle;
    private final boolean packAtLoad;
    // Null until the first build has finished
    private volatile Built built;

    @Autowired
    BrowserDataStore(TransitGraph graph,
                     @Value("${railradius.browser-data.directory:data/browser-data}") String directory,
                     @Value("${railradius.search.engine-dir:../engine/target/release}") String engineDirectory,
                     @Value(BinaryCacheStore.FILE_SETTING) String storeFile,
                     @Value("${railradius.browser-data.pack-at-load:false}") boolean packAtLoad) {
        this(graph, Path.of(directory), NativeEngine.required(engineDirectory),
                new BrotliTool(List.of("brotli"), BROTLI_TIMEOUT),
                Path.of(storeFile).resolveSibling(PackedBundle.FILE_NAME), packAtLoad);
    }

    BrowserDataStore(TransitGraph graph, Path directory, NativeEngine engine, BrotliTool brotli, Path bundle,
                     boolean packAtLoad) {
        this.graph = graph;
        this.bundle = bundle.toAbsolutePath();
        this.packAtLoad = packAtLoad;
        this.directory = directory.toAbsolutePath();
        this.engine = engine;
        this.brotli = brotli;
    }

    /**
     * Builds the files of the graph served now and publishes them, unless another graph is served by then. One build at
     * a time: the end of an earlier one would delete the files of a later one and take over what is published. The
     * returned future is done once the build has ended, well or not.
     */
    @Async
    public synchronized CompletableFuture<Void> buildServed() {
        ServedGraph served = graph.served();
        long startMs = System.currentTimeMillis();
        try {
            List<BuiltRegion> regions = writeAll(served);
            if (graph.served() != served) {
                log.info("Browser data of {} regions not published: another graph is served by now", regions.size());
                return CompletableFuture.completedFuture(null);
            }
            built = new Built(new WeakReference<>(served), regions);
            // Those of earlier graphs. A file a client is still downloading may stay until the next build
            VersionedGzipFiles.delete(directory, FILES, regions.stream()
                    .flatMap(region -> Stream.of(region.published().file(), region.published().brotliPath()))
                    .collect(Collectors.toSet()));
            log.info("Browser data built in {} ms: {}", System.currentTimeMillis() - startMs, regions.stream()
                    .map(region -> String.format("%s %s (%.1f MB gzipped)", region.published().region(),
                            region.published().version(), region.published().sizeBytes() / 1e6))
                    .collect(Collectors.joining(", ")));
            writeBrotliFiles(served, regions);
            if (packAtLoad) {
                writePackedFiles(served, regions);
            } else {
                addBundledFiles(regions);
            }
        } catch (IOException | RuntimeException e) {
            log.error("Failed to build the browser data in {}", directory, e);
        }
        return CompletableFuture.completedFuture(null);
    }

    /** After publishing, as this takes longer than all before: until a region's is there, its file goes out gzipped. */
    private void writeBrotliFiles(ServedGraph served, List<BuiltRegion> regions) {
        for (BuiltRegion region : regions) {
            // The next graph's files wait for this build
            if (graph.served() != served) return;
            Published published = region.published();
            if (published.brotliFile().isEmpty()) brotli.compress(published.file(), published.brotliPath());
        }
    }

    /** The packed files and updates that came with the store, for the regions whose version they are of. */
    private void addBundledFiles(List<BuiltRegion> regions) throws IOException {
        Map<String, String> versions = regions.stream().collect(Collectors.toMap(
                region -> region.published().region(), region -> region.published().version()));
        Map<String, PackedTimetables.Made> made = PackedBundle.extract(bundle, versions, directory);
        regions.stream().map(BuiltRegion::published)
                .filter(published -> made.containsKey(published.region()))
                .forEach(published -> publish(published.with(made.get(published.region()))));
        log.info("Packed browser data of {} of {} regions came with the store", made.size(), regions.size());
    }

    /**
     * Last of all, as this takes longest, and one region after the other, so that searches keep the other processors:
     * until a region's is there, browsers take its quick file.
     */
    private void writePackedFiles(ServedGraph served, List<BuiltRegion> regions) throws IOException {
        Map<StoreRegion, List<FeedTimespan>> feeds =
                StoreRegion.feedsByRegion(served, regions.stream().map(BuiltRegion::region).toList());
        for (BuiltRegion region : regions) {
            if (graph.served() != served) return;
            long startMs = System.currentTimeMillis();
            try {
                PackedTimetables.Made made = writePacked(served, region, feeds.get(region.region()));
                publish(region.published().with(made));
                log.info("Browser data of {} packed to {} in {} ms ({} MB, {} updates)", region.published().region(),
                        made.packed().version(), System.currentTimeMillis() - startMs,
                        String.format("%.1f", made.packed().sizeBytes() / 1e6), made.updates().size());
            } catch (IOException | RuntimeException e) {
                log.error("Failed to pack the browser data of {}", region.published().region(), e);
            }
        }
    }

    private PackedTimetables.Made writePacked(ServedGraph served, BuiltRegion region, List<FeedTimespan> feeds)
            throws IOException {
        Path raw = Files.createTempFile(directory, FILE_PREFIX, PartFiles.SUFFIX);
        try {
            BrowserDataFile.write(served, region.region(), feeds, raw);
            PackedTimetables timetables = new PackedTimetables(engine, directory.resolve(VERSIONS), directory);
            PackedTimetables.Made made = timetables.make(
                    region.published().region(), region.published().version(), raw, graph.todayEpochDay());
            timetables.store(region.published().region(), region.published().version(), raw);
            return made;
        } finally {
            Files.deleteIfExists(raw);
        }
    }

    /** Puts the region's new entry in place of its old one. Only the build writes {@link #built}. */
    private void publish(Published published) {
        Built now = built;
        built = new Built(now.source(), now.regions().stream()
                .map(region -> region.published().region().equals(published.region())
                        ? new BuiltRegion(region.region(), published) : region)
                .toList());
    }

    /** The files of the graph served now, in store order; empty while they are built, or if their build failed. */
    public List<Published> current() {
        return currentBuilt(graph.served())
                .map(now -> now.regions().stream().map(BuiltRegion::published).toList())
                .orElse(List.of());
    }

    /**
     * The served graph and region whose file has this version: the ones whose store positions a browser's rides name
     * (#11), relative to the region's ranges. Empty if the version is not a current one.
     */
    Optional<ServedRegion> servedWithVersion(String version) {
        ServedGraph served = graph.served();
        return currentBuilt(served).flatMap(now -> now.regions().stream()
                .filter(region -> region.published().version().equals(version))
                .findFirst()
                .map(region -> new ServedRegion(served, region.region())));
    }

    /** The files built, if they are of this graph. */
    private Optional<Built> currentBuilt(ServedGraph served) {
        Built now = built;
        return now != null && now.source().get() == served ? Optional.of(now) : Optional.empty();
    }

    /** Writes the regions' files side by side; returns them in store order, once all have ended. */
    private List<BuiltRegion> writeAll(ServedGraph served) throws IOException {
        Files.createDirectories(directory);
        // Of a build whose process was killed
        VersionedGzipFiles.delete(directory, FILE_PREFIX + "*" + PartFiles.SUFFIX, Set.of());
        List<StoreRegion> regions = StoreRegion.of(served);
        Map<StoreRegion, List<FeedTimespan>> feeds = StoreRegion.feedsByRegion(served, regions);
        List<Step<BuiltRegion>> writing = regions.stream()
                .map(region -> Step.start("browser-data-" + region.name(),
                        () -> new BuiltRegion(region, write(served, region, feeds.get(region)))))
                .toList();
        List<BuiltRegion> written = new ArrayList<>();
        RuntimeException failure = null;
        for (Step<BuiltRegion> region : writing) {
            try {
                written.add(region.join());
            } catch (RuntimeException e) {
                failure = e;
            }
        }
        if (failure != null) throw failure;
        return List.copyOf(written);
    }

    private Published write(ServedGraph served, StoreRegion region, List<FeedTimespan> feeds) throws IOException {
        Path raw = Files.createTempFile(directory, FILE_PREFIX, PartFiles.SUFFIX);
        try {
            BrowserDataFile.write(served, region, feeds, raw);
            VersionedFile file = writeQuick(engine, raw, directory);
            return new Published(region.name(), file.version(), file.file(), file.sizeBytes(), region.bounds(served),
                    null);
        } finally {
            Files.deleteIfExists(raw);
        }
    }

    /**
     * The quick file of an unpacked one, as browsers get it, in the directory. Its version is the region's, by which
     * the data refresh names what it packs.
     */
    static VersionedFile writeQuick(NativeEngine engine, Path raw, Path directory) throws IOException {
        Path packed = Files.createTempFile(directory, FILE_PREFIX, PartFiles.SUFFIX);
        try {
            engine.pack(raw, packed);
            return VersionedGzipFiles.write(directory, FILE_PREFIX, FILE_SUFFIX, out -> Files.copy(packed, out));
        } finally {
            Files.deleteIfExists(packed);
        }
    }
}
