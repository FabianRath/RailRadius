package com.railradius.service;

import com.railradius.dto.AdminLandscape;
import com.railradius.dto.LandscapeFileInfo;
import com.railradius.dto.LandscapeInfo;
import com.railradius.service.LandscapeField.Grid;
import com.railradius.service.LandscapeFile.Heights;
import com.railradius.service.VersionedGzipFiles.VersionedFile;
import com.railradius.util.PartFiles;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The landscape's terrain, built ahead for the page (#464): the stations with their tracks and the heights in a coarse
 * and a full size, as gzipped files named by their content, built after each serve once the browser data is. Like
 * {@link BrowserDataStore}'s they are published only while the graph they were built from is served. A separate bean
 * so that {@code @Async} goes through Spring's proxy.
 */
@Component
// A start from the store calls buildServed while the beans are still made, so its thread has to be there by then
@DependsOn("landscapeExecutor")
@Slf4j
public class LandscapeStore {

    private static final String API_PATH = "/api/landscape/";
    public static final String HEIGHTS_SUFFIX = ".bin";
    public static final String STATIONS_SUFFIX = ".json";
    private static final String FILE_PREFIX = "landscape-";

    private record PublishedFiles(VersionedFile coarse, VersionedFile full, VersionedFile stations) {}

    // The source weakly, so that a replaced graph can go before the next files are built
    private record Built(WeakReference<ServedGraph> source, PublishedFiles files) {}

    private final TransitGraph graph;
    private final AdminLandscapeView network;
    private final ObjectMapper json;
    private final Path directory;
    private final Path waterMask;
    private final int maxCells;
    // Null until the first build has finished, and after one of a graph without trains in Europe
    private volatile Built built;

    @Autowired
    LandscapeStore(TransitGraph graph, AdminLandscapeView network, ObjectMapper json,
                   @Value("${railradius.landscape.directory:data/landscape}") String directory,
                   @Value("${railradius.landscape.water-mask-file:data/water-mask.bin}") String waterMask) {
        this(graph, network, json, Path.of(directory), Path.of(waterMask), LandscapeField.MAX_CELLS);
    }

    /** maxCells: the most cells along the grid's longer side; fewer in tests. */
    LandscapeStore(TransitGraph graph, AdminLandscapeView network, ObjectMapper json, Path directory,
                   Path waterMask, int maxCells) {
        this.graph = graph;
        this.network = network;
        this.json = json;
        this.directory = directory.toAbsolutePath();
        this.waterMask = waterMask.toAbsolutePath();
        this.maxCells = maxCells;
    }

    /**
     * Builds the files of the graph served now and publishes them, unless another graph is served by then. On a thread
     * of low priority, one build at a time.
     */
    @Async("landscapeExecutor")
    public synchronized void buildServed() {
        ServedGraph served = graph.served();
        long startMs = System.currentTimeMillis();
        try {
            Files.createDirectories(directory);
            // Of a build whose process was killed
            VersionedGzipFiles.delete(directory, FILE_PREFIX + "*" + PartFiles.SUFFIX, Set.of());
            AdminLandscape landscape = network.get();
            if (landscape.getStations().isEmpty()) {
                log.info("No landscape files: no trains in Europe");
                return;
            }
            PublishedFiles files = write(landscape);
            if (graph.served() != served) {
                log.info("Landscape files not published: another graph is served by now");
                return;
            }
            built = new Built(new WeakReference<>(served), files);
            VersionedGzipFiles.delete(directory, FILE_PREFIX + "*.gz",
                    Set.of(files.coarse.file(), files.full.file(), files.stations.file()));
            log.info("Landscape files built in {} ms: coarse {} ({} MB), full {} ({} MB), stations {} ({} MB)",
                    System.currentTimeMillis() - startMs, files.coarse.version(), megabytes(files.coarse),
                    files.full.version(), megabytes(files.full), files.stations.version(), megabytes(files.stations));
        } catch (IOException | RuntimeException e) {
            log.error("Failed to build the landscape files in {}", directory, e);
        }
    }

    /** The files of the graph served now; empty while they are built, if their build failed or without trains. */
    public Optional<LandscapeInfo> current() {
        return currentFiles().map(files -> new LandscapeInfo(info(files.coarse, HEIGHTS_SUFFIX),
                info(files.full, HEIGHTS_SUFFIX), info(files.stations, STATIONS_SUFFIX)));
    }

    /** The gzipped heights of that version, if it is a current one. */
    public Optional<Path> heights(String version) {
        return currentFiles().flatMap(files -> Stream.of(files.coarse, files.full)
                .filter(file -> file.version().equals(version))
                .findFirst()
                .map(VersionedFile::file));
    }

    /** The gzipped stations of that version, if it is the current one. */
    public Optional<Path> stations(String version) {
        return currentFiles().map(PublishedFiles::stations)
                .filter(file -> file.version().equals(version))
                .map(VersionedFile::file);
    }

    private Optional<PublishedFiles> currentFiles() {
        Built now = built;
        return now != null && now.source().get() == graph.served() ? Optional.of(now.files()) : Optional.empty();
    }

    /** One after the other, so that as few arrays of the grid's size as can be are held at once. */
    private PublishedFiles write(AdminLandscape landscape) throws IOException {
        Grid grid = LandscapeField.gridAround(landscape.getStations(), landscape.getStretches(), maxCells)
                .roundedUp(LandscapeFile.COARSE_FACTOR);
        VersionedFile stations = VersionedGzipFiles.write(directory, FILE_PREFIX, STATIONS_SUFFIX,
                out -> LandscapeFile.writeStations(out, landscape, grid.cellKm(), json));
        Heights full = new Heights(grid,
                LandscapeField.heights(grid, landscape.getStations(), landscape.getStretches()));
        flattenWater(full, landscape);
        double busiest = LandscapeField.busiest(landscape.getStations());
        VersionedFile fullFile = VersionedGzipFiles.write(directory, FILE_PREFIX, HEIGHTS_SUFFIX,
                out -> LandscapeFile.writeHeights(out, full, busiest));
        Heights coarse = LandscapeFile.coarse(full);
        VersionedFile coarseFile = VersionedGzipFiles.write(directory, FILE_PREFIX, HEIGHTS_SUFFIX,
                out -> LandscapeFile.writeHeights(out, coarse, busiest));
        log.info("Landscape grid {} x {} of {} km", grid.width(), grid.height(), String.format("%.2f", grid.cellKm()));
        return new PublishedFiles(coarseFile, fullFile, stations);
    }

    private void flattenWater(Heights heights, AdminLandscape landscape) {
        try {
            boolean[] water = WaterMask.over(waterMask, heights.grid());
            LandscapeField.flattenWater(heights.grid(), heights.values(), water, landscape.getStations());
        } catch (IOException e) {
            log.warn("The landscape keeps slopes on the water, as there is no water mask (scripts/water-mask.mjs): {}",
                    e.toString());
        }
    }

    private static LandscapeFileInfo info(VersionedFile file, String suffix) {
        return new LandscapeFileInfo(file.version(), API_PATH + file.version() + suffix, file.sizeBytes());
    }

    private static String megabytes(VersionedFile file) {
        return String.format("%.2f", file.sizeBytes() / 1e6);
    }
}
