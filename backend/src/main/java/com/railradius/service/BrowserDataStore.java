package com.railradius.service;

import com.railradius.util.BestGzipOutputStream;
import com.railradius.util.ContentVersion;
import com.railradius.util.Step;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
    private static final String FILE_SUFFIX = ".bin.gz";
    private static final String PART_SUFFIX = ".part";

    /**
     * A built file: its region's name, version, where it is, its gzipped size and the region's west, south, east and
     * north (null without coordinates).
     */
    public record Published(String region, String version, Path file, long sizeBytes, double[] bounds) {}

    /** The served graph a version's file was built from, and the region of the graph it holds. */
    record ServedRegion(ServedGraph served, StoreRegion region) {}

    private record BuiltRegion(StoreRegion region, Published published) {}

    private record Built(ServedGraph source, List<BuiltRegion> regions) {}

    private final TransitGraph graph;
    private final Path directory;
    // Null until the first build has finished
    private volatile Built built;

    BrowserDataStore(TransitGraph graph,
                     @Value("${railradius.browser-data.directory:data/browser-data}") String directory) {
        this.graph = graph;
        this.directory = Path.of(directory).toAbsolutePath();
    }

    /** Builds the files of the graph served now and publishes them, unless another graph is served by then. */
    @Async
    public void buildServed() {
        ServedGraph served = graph.served();
        long startMs = System.currentTimeMillis();
        List<BuiltRegion> regions = new ArrayList<>();
        try {
            writeAll(served, regions);
            if (graph.served() != served) {
                log.info("Browser data of {} regions not published: another graph is served by now", regions.size());
                deleteFiles(regions);
                return;
            }
            built = new Built(served, List.copyOf(regions));
            deleteOthers(regions.stream().map(region -> region.published().file()).collect(Collectors.toSet()));
            log.info("Browser data built in {} ms: {}", System.currentTimeMillis() - startMs, regions.stream()
                    .map(region -> String.format("%s %s (%.1f MB gzipped)", region.published().region(),
                            region.published().version(), region.published().sizeBytes() / 1e6))
                    .collect(Collectors.joining(", ")));
        } catch (IOException | RuntimeException e) {
            log.error("Failed to build the browser data in {}", directory, e);
            deleteFiles(regions);
        }
    }

    /** The files of the graph served now, in store order; empty while they are built, or if their build failed. */
    public List<Published> current() {
        return currentBuilt().map(now -> now.regions().stream().map(BuiltRegion::published).toList())
                .orElse(List.of());
    }

    /**
     * The served graph and region whose file has this version: the ones whose store positions a browser's rides name
     * (#11), relative to the region's ranges. Empty if the version is not a current one.
     */
    Optional<ServedRegion> servedWithVersion(String version) {
        return currentBuilt().flatMap(now -> now.regions().stream()
                .filter(region -> region.published().version().equals(version))
                .findFirst()
                .map(region -> new ServedRegion(now.source(), region.region())));
    }

    private Optional<Built> currentBuilt() {
        Built now = built;
        return now != null && now.source() == graph.served() ? Optional.of(now) : Optional.empty();
    }

    /** Writes the regions' files side by side; adds those written in store order, also if another one failed. */
    private void writeAll(ServedGraph served, List<BuiltRegion> written) throws IOException {
        Files.createDirectories(directory);
        List<StoreRegion> regions = StoreRegion.of(served);
        Map<StoreRegion, List<FeedTimespan>> feeds = StoreRegion.feedsByRegion(served, regions);
        List<Step<BuiltRegion>> writing = regions.stream()
                .map(region -> Step.start("browser-data-" + region.name(), () -> {
                    try {
                        return new BuiltRegion(region, write(served, region, feeds.get(region)));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })).toList();
        RuntimeException failure = null;
        for (Step<BuiltRegion> region : writing) {
            try {
                written.add(region.join());
            } catch (RuntimeException e) {
                failure = e;
            }
        }
        if (failure != null) throw failure;
    }

    private Published write(ServedGraph served, StoreRegion region, List<FeedTimespan> feeds) throws IOException {
        Path raw = Files.createTempFile(directory, FILE_PREFIX, PART_SUFFIX);
        Path gzipped = Files.createTempFile(directory, FILE_PREFIX, FILE_SUFFIX + PART_SUFFIX);
        try {
            BrowserDataFile.write(served, region, feeds, raw);
            String version = gzip(raw, gzipped);
            Path file = directory.resolve(FILE_PREFIX + version + FILE_SUFFIX);
            Files.move(gzipped, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return new Published(region.name(), version, file, Files.size(file), region.bounds(served));
        } finally {
            Files.deleteIfExists(raw);
            Files.deleteIfExists(gzipped);
        }
    }

    /** Gzips from into to and returns the version of the gzipped bytes. */
    private static String gzip(Path from, Path to) throws IOException {
        MessageDigest digest = ContentVersion.digest();
        try (InputStream in = Files.newInputStream(from);
             OutputStream out = new BestGzipOutputStream(new DigestOutputStream(Files.newOutputStream(to), digest))) {
            in.transferTo(out);
        }
        return ContentVersion.of(digest);
    }

    /** Deletes the files of earlier graphs. A file a client is still downloading may stay until the next build. */
    private void deleteOthers(Set<Path> keep) {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, FILE_PREFIX + "*" + FILE_SUFFIX)) {
            for (Path file : files) {
                if (keep.contains(file)) continue;
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    log.debug("Could not delete {} yet", file, e);
                }
            }
        } catch (IOException e) {
            log.warn("Could not delete old browser data in {}", directory, e);
        }
    }

    /** Deletes files built for a graph that is not published, unless the published graph has the same file. */
    private void deleteFiles(List<BuiltRegion> regions) {
        Set<Path> kept = current().stream().map(Published::file).collect(Collectors.toSet());
        for (BuiltRegion region : regions) {
            if (kept.contains(region.published().file())) continue;
            try {
                Files.deleteIfExists(region.published().file());
            } catch (IOException e) {
                log.warn("Could not delete {}", region.published().file(), e);
            }
        }
    }
}
