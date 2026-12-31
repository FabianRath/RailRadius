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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * The gzipped {@link BrowserDataFile} of each region of the served graph (#9, #258), built after each serve off the
 * caller's thread. Each file's version is a hash of the gzipped file, so it changes exactly when the region's data or
 * the format does and a browser can cache it for good. They are published only while the graph they were built from is
 * still served: after a reload, nothing is published until all the new graph's files are ready, so a browser never
 * searches on data the server no longer has.
 * A separate bean so that {@code @Async} goes through Spring's proxy.
 */
@Component
@Slf4j
public class BrowserDataStore {

    private static final String FILE_PREFIX = "browser-data-";
    private static final String FILE_SUFFIX = ".bin";
    private static final String FILES = FILE_PREFIX + "*" + FILE_SUFFIX + ".gz";

    /**
     * A built file: its region's name, version, where it is, its gzipped size and the region's west, south, east and
     * north (null without coordinates).
     */
    public record Published(String region, String version, Path file, long sizeBytes, double[] bounds) {}

    /** The served graph a version's file was built from, and the region of the graph it holds. */
    record ServedRegion(ServedGraph served, StoreRegion region) {}

    private record BuiltRegion(StoreRegion region, Published published) {}

    // The source weakly, so that a replaced graph can go before the next files are built
    private record Built(WeakReference<ServedGraph> source, List<BuiltRegion> regions) {}

    private final TransitGraph graph;
    private final Path directory;
    private final NativeEngine engine;
    // Null until the first build has finished
    private volatile Built built;

    @Autowired
    BrowserDataStore(TransitGraph graph,
                     @Value("${railradius.browser-data.directory:data/browser-data}") String directory,
                     @Value("${railradius.search.engine-dir:../engine/target/release}") String engineDirectory) {
        this(graph, Path.of(directory), NativeEngine.required(engineDirectory));
    }

    BrowserDataStore(TransitGraph graph, Path directory, NativeEngine engine) {
        this.graph = graph;
        this.directory = directory.toAbsolutePath();
        this.engine = engine;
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
            VersionedGzipFiles.delete(directory, FILES,
                    regions.stream().map(region -> region.published().file()).collect(Collectors.toSet()));
            log.info("Browser data built in {} ms: {}", System.currentTimeMillis() - startMs, regions.stream()
                    .map(region -> String.format("%s %s (%.1f MB gzipped)", region.published().region(),
                            region.published().version(), region.published().sizeBytes() / 1e6))
                    .collect(Collectors.joining(", ")));
        } catch (IOException | RuntimeException e) {
            log.error("Failed to build the browser data in {}", directory, e);
        }
        return CompletableFuture.completedFuture(null);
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
        Path packed = Files.createTempFile(directory, FILE_PREFIX, PartFiles.SUFFIX);
        try {
            BrowserDataFile.write(served, region, feeds, raw);
            engine.pack(raw, packed);
            VersionedFile file = VersionedGzipFiles.write(directory, FILE_PREFIX, FILE_SUFFIX,
                    out -> Files.copy(packed, out));
            return new Published(region.name(), file.version(), file.file(), file.sizeBytes(), region.bounds(served));
        } finally {
            Files.deleteIfExists(raw);
            Files.deleteIfExists(packed);
        }
    }
}
