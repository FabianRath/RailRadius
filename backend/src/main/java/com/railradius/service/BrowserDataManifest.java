package com.railradius.service;

import com.railradius.dto.BrowserDataInfo;
import com.railradius.dto.BrowserDataPacked;
import com.railradius.dto.BrowserDataRegion;
import com.railradius.dto.BrowserDataUpdate;
import com.railradius.util.ContentVersion;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * What a browser needs to search exactly as the server does (#12): the served graph's data file of each region (#258),
 * the version of the engine the page loads, and the server's today, which decides the days already past. A browser
 * that holds anything else would find other stations, so it searches on the server.
 */
@Service
@Slf4j
public class BrowserDataManifest {

    private static final String DATA_PATH = "/api/browser-data/";
    // The data file's path ends in it, after the version
    public static final String DATA_SUFFIX = ".bin";
    public static final String PACKED_SUFFIX = PackedTimetables.PACKED_SUFFIX;
    public static final String UPDATE_SUFFIX = PackedTimetables.UPDATE_SUFFIX;
    // Relative to the frontend's static location, where scripts/engine.sh builds it
    private static final String ENGINE_PATH = "engine/search.wasm";
    // The region the top-level fields describe, as before regions had their own files
    private static final String DEFAULT_REGION = "europe";

    private final BrowserDataStore dataStore;
    private final TransitGraph graph;
    private final Resource engine;
    // The engine's version by the file's modification time and size: the frontend is served from disk, so a deploy
    // can replace the engine while the app runs
    private volatile EngineFile engineFile;

    private record EngineFile(long lastModifiedMs, long sizeBytes, String version) {}

    public BrowserDataManifest(BrowserDataStore dataStore, TransitGraph graph, ResourceLoader resourceLoader,
                               @Value("${spring.web.resources.static-locations:classpath:/static/}")
                               String staticLocation) {
        this.dataStore = dataStore;
        this.graph = graph;
        this.engine = resourceLoader.getResource(staticLocation + ENGINE_PATH);
    }

    /** Empty while the data files are built, or if the engine is not built: browsers then search on the server. */
    public Optional<BrowserDataInfo> current() {
        List<BrowserDataStore.Published> data = dataStore.current();
        Optional<String> engineVersion = engineVersion();
        if (data.isEmpty() || engineVersion.isEmpty()) return Optional.empty();
        BrowserDataStore.Published main = data.stream().filter(published -> published.region().equals(DEFAULT_REGION))
                .findFirst().orElse(data.getFirst());
        List<BrowserDataRegion> regions = data.stream()
                .map(published -> new BrowserDataRegion(published.region(), published.version(), path(published),
                        published.sizeBytes(), published.bounds(), packedOf(published)))
                .toList();
        return Optional.of(new BrowserDataInfo(main.version(), path(main), main.sizeBytes(), engineVersion.get(),
                LocalDate.ofEpochDay(graph.todayEpochDay()).toString(), regions));
    }

    /** The file of that version, if it is a current one. */
    public Optional<BrowserDataStore.Published> file(String version) {
        return dataStore.current().stream().filter(published -> published.version().equals(version)).findFirst();
    }

    /** The packed file of that version, if it is a current one. */
    public Optional<Path> packedFile(String version) {
        return dataStore.current().stream().map(BrowserDataStore.Published::packed)
                .filter(made -> made != null && made.packed().version().equals(version))
                .map(made -> made.packed().file())
                .findFirst();
    }

    private static BrowserDataPacked packedOf(BrowserDataStore.Published published) {
        PackedTimetables.Made made = published.packed();
        if (made == null) return null;
        List<BrowserDataUpdate> updates = made.updates().stream()
                .map(update -> new BrowserDataUpdate(update.from(), DATA_PATH + update.version() + UPDATE_SUFFIX,
                        update.sizeBytes()))
                .toList();
        return new BrowserDataPacked(DATA_PATH + made.packed().version() + PACKED_SUFFIX, made.packed().sizeBytes(),
                updates);
    }

    /** The update file of that version, if it is a current one. */
    public Optional<Path> updateFile(String version) {
        return dataStore.current().stream().map(BrowserDataStore.Published::packed)
                .filter(made -> made != null)
                .flatMap(made -> made.updates().stream())
                .filter(update -> update.version().equals(version))
                .map(PackedTimetables.Update::file)
                .findFirst();
    }

    private static String path(BrowserDataStore.Published published) {
        return DATA_PATH + published.version() + DATA_SUFFIX;
    }

    private Optional<String> engineVersion() {
        try {
            if (!engine.exists()) return Optional.empty();
            long lastModifiedMs = engine.lastModified();
            long sizeBytes = engine.contentLength();
            EngineFile known = engineFile;
            if (known == null || known.lastModifiedMs() != lastModifiedMs || known.sizeBytes() != sizeBytes) {
                known = new EngineFile(lastModifiedMs, sizeBytes, ContentVersion.of(engine.getContentAsByteArray()));
                engineFile = known;
            }
            return Optional.of(known.version());
        } catch (IOException e) {
            log.warn("Could not read the browser engine {}", engine, e);
            return Optional.empty();
        }
    }
}
