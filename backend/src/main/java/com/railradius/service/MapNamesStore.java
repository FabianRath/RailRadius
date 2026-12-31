package com.railradius.service;

import com.railradius.dto.StationLabel;
import com.railradius.util.BestGzipOutputStream;
import com.railradius.util.ContentVersion;
import com.railradius.util.PartFiles;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The files of station names by area ({@link RegionNames}) of every region of the served graph (#481), built after each
 * serve off the caller's thread: {@code <version>/<region>/<file>}, the JSON ones gzipped, the version a hash of them
 * all. A numbered answer names stations by these files' numbers, so the version before stays for one refresh, for the
 * pages and answers that began with it.
 * <p>
 * A version is served only once its marker file is there, written last, so a half-written one never is, also after a
 * restart. A separate bean so that {@code @Async} goes through Spring's proxy.
 */
@Component
@Slf4j
public class MapNamesStore {

    // Of each version folder, written once all its files are there; its time says which version was current last
    private static final String COMPLETE = "complete";
    private static final String NUMBERS_FILE = "stations.json";
    private static final String GZIP_SUFFIX = ".gz";
    private static final String JSON_SUFFIX = ".json";
    // The names romanized only, for a language the name data lacks
    private static final String ANY_LANGUAGE = "";
    // What a request may name: no other text becomes a path
    private static final Pattern VERSION = Pattern.compile("[0-9a-f]{16}");
    private static final Pattern REGION = Pattern.compile("[a-z]+(-[a-z]+)*");
    private static final Pattern FILE = Pattern.compile("next\\.bin|\\d{1,5}-(8|10)\\.bin|(hubs|names)(-[a-z]{2,3})?\\.json");
    private static final Pattern LANGUAGE_SUFFIX = Pattern.compile("-[a-z]+(?=\\.json$)");

    /** The version built last, and the graph it is of, weakly, so that a replaced one can go. */
    private record Published(WeakReference<ServedGraph> source, String version,
                             Map<String, StationNumbering> regions) {}

    private final TransitGraph graph;
    private final JsonMapper json;
    private final Path directory;
    private final Supplier<StationNameLocalizer> nameLocalizer;
    // The numbered stations of a version before, read once from its file
    private final Map<Path, NumberedIds> numbersRead = new ConcurrentHashMap<>();
    // Null until the first build has finished
    private volatile Published published;

    @Autowired
    MapNamesStore(TransitGraph graph, JsonMapper json,
                  @Value("${railradius.map-names.directory:data/map-names}") String directory,
                  @Value(StationNameLocalizer.FILE_SETTING) String namesFile) {
        this(graph, json, Path.of(directory), () -> StationNameLocalizer.read(Path.of(namesFile)));
    }

    MapNamesStore(TransitGraph graph, JsonMapper json, Path directory, Supplier<StationNameLocalizer> nameLocalizer) {
        this.graph = graph;
        this.json = json;
        this.directory = directory.toAbsolutePath();
        this.nameLocalizer = nameLocalizer;
    }

    /**
     * Builds the files of the graph served now and publishes them, unless another graph is served by then. One build at
     * a time. The returned future is done once the build has ended, well or not.
     */
    @Async
    public synchronized CompletableFuture<Void> buildServed() {
        ServedGraph served = graph.served();
        long startMs = System.currentTimeMillis();
        try {
            Map<String, RegionNames.Built> regions = build(served);
            if (regions.isEmpty()) return CompletableFuture.completedFuture(null);
            Map<String, byte[]> files = filesOf(regions);
            String version = versionOf(files);
            write(version, files);
            if (graph.served() != served) {
                log.info("Names by area not published: another graph is served by now");
                return CompletableFuture.completedFuture(null);
            }
            markComplete(version);
            published = new Published(new WeakReference<>(served), version, regions.entrySet().stream()
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                            region -> StationNumbering.of(version, region.getKey(), region.getValue()))));
            deleteAllBut(version);
            log.info("Names by area {} built in {} ms: {}", version, System.currentTimeMillis() - startMs,
                    sizes(regions.keySet(), files));
        } catch (IOException | RuntimeException e) {
            log.error("Failed to build the names by area in {}", directory, e);
        }
        return CompletableFuture.completedFuture(null);
    }

    /** The version of the graph served now; empty while it is built, or if its build failed. */
    public Optional<String> currentVersion() {
        Published now = published;
        return now != null && now.source().get() == graph.served() ? Optional.of(now.version()) : Optional.empty();
    }

    /** The region's numbers in the files of the graph; empty while they are built or without stations there. */
    Optional<StationNumbering> numbering(ServedGraph served, String region) {
        Published now = published;
        if (now == null || now.source().get() != served) return Optional.empty();
        return Optional.ofNullable(now.regions().get(region));
    }

    /** Whether that version's files are still there: the current one or the one before. */
    public boolean has(String version) {
        return VERSION.matcher(version).matches() && Files.isRegularFile(directory.resolve(version).resolve(COMPLETE));
    }

    /** A region's numbered station IDs in that version; empty for a version or region that is not there. */
    Optional<NumberedIds> stationIds(String version, String region) {
        if (!has(version) || !REGION.matcher(region).matches()) return Optional.empty();
        Published now = published;
        if (now != null && now.version().equals(version)) {
            return Optional.ofNullable(now.regions().get(region)).map(StationNumbering::numberedIds);
        }
        Path file = directory.resolve(version).resolve(region).resolve(NUMBERS_FILE);
        if (!Files.isRegularFile(file)) return Optional.empty();
        return Optional.of(numbersRead.computeIfAbsent(file,
                path -> NumberedIds.of(List.of(json.readValue(path.toFile(), String[].class)))));
    }

    /**
     * The file of that version and region, the JSON ones gzipped; for a language without files of its own, those of
     * the romanized names. Empty for any other name or a version that is not there.
     */
    public Optional<Path> file(String version, String region, String name) {
        if (!has(version) || !REGION.matcher(region).matches() || !FILE.matcher(name).matches()) return Optional.empty();
        Path folder = directory.resolve(version).resolve(region);
        boolean json = name.endsWith(JSON_SUFFIX);
        Path file = folder.resolve(json ? name + GZIP_SUFFIX : name);
        if (json && !Files.isRegularFile(file)) {
            file = folder.resolve(LANGUAGE_SUFFIX.matcher(name).replaceFirst(ANY_LANGUAGE) + GZIP_SUFFIX);
        }
        return Optional.of(file).filter(Files::isRegularFile);
    }

    /** Per region of the graph with stations on the map. */
    private Map<String, RegionNames.Built> build(ServedGraph served) {
        Map<String, List<StationLabel>> byRegion = StationLabels.of(served).stream()
                .collect(Collectors.groupingBy(label -> StoreRegion.regionOf(served, label.getId()), TreeMap::new,
                        Collectors.toList()));
        StationNameLocalizer localizer = nameLocalizer.get();
        Map<String, Map<String, String>> shown = new TreeMap<>();
        Stream.concat(localizer.languages().stream(), Stream.of(ANY_LANGUAGE)).forEach(language ->
                shown.put(language, localizer.names(served.stations().values(), language)));
        Map<String, RegionNames.Built> built = new TreeMap<>();
        byRegion.forEach((region, labels) -> built.put(region, RegionNames.of(labels, shown, json)));
        return built;
    }

    /** {@code <region>/<name>} → content as it lies on disk. */
    private Map<String, byte[]> filesOf(Map<String, RegionNames.Built> regions) {
        Map<String, byte[]> files = new TreeMap<>();
        regions.forEach((region, built) -> {
            built.files().forEach((name, content) -> {
                if (name.endsWith(JSON_SUFFIX)) files.put(region + "/" + name + GZIP_SUFFIX, gzip(content));
                else files.put(region + "/" + name, content);
            });
            files.put(region + "/" + NUMBERS_FILE, json.writeValueAsBytes(
                    built.stations().stream().map(StationLabel::getId).toList()));
        });
        return files;
    }

    private static String versionOf(Map<String, byte[]> files) {
        MessageDigest digest = ContentVersion.digest();
        files.forEach((name, content) -> {
            digest.update(name.getBytes(StandardCharsets.UTF_8));
            digest.update(content);
        });
        return ContentVersion.of(digest);
    }

    /** Writes what the version's folder lacks or has otherwise. */
    private void write(String version, Map<String, byte[]> files) throws IOException {
        Path folder = directory.resolve(version);
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            Path file = folder.resolve(entry.getKey());
            if (Files.isRegularFile(file) && Arrays.equals(Files.readAllBytes(file), entry.getValue())) continue;
            Files.createDirectories(file.getParent());
            Path part = PartFiles.partOf(file);
            Files.write(part, entry.getValue());
            PartFiles.moveOver(part, file);
        }
    }

    /**
     * Only for a version that is published: one without a marker is not served, is not taken for the version before and
     * goes with the next build.
     */
    private void markComplete(String version) throws IOException {
        Path complete = directory.resolve(version).resolve(COMPLETE);
        if (Files.notExists(complete)) Files.createFile(complete);
        Files.setLastModifiedTime(complete, FileTime.from(Instant.now()));
    }

    /** Keeps this version and the newest other whole one. */
    private void deleteAllBut(String version) throws IOException {
        numbersRead.clear();
        try (Stream<Path> folders = Files.list(directory)) {
            List<Path> others = folders.filter(folder -> !folder.getFileName().toString().equals(version)).toList();
            Optional<Path> before = others.stream()
                    .filter(folder -> Files.isRegularFile(folder.resolve(COMPLETE)))
                    .max(Comparator.comparing(folder -> folder.resolve(COMPLETE).toFile().lastModified()));
            others.stream().filter(folder -> !before.equals(Optional.of(folder))).forEach(MapNamesStore::delete);
        }
    }

    // The marker first, so a folder half deleted is not served; a file a client is downloading may stay until the next
    private static void delete(Path folder) {
        try {
            Files.deleteIfExists(folder.resolve(COMPLETE));
            try (Stream<Path> paths = Files.walk(folder)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        } catch (IOException e) {
            log.warn("Could not delete the old names in {}", folder, e);
        }
    }

    private static String sizes(Iterable<String> regions, Map<String, byte[]> files) {
        StringBuilder sizes = new StringBuilder();
        regions.forEach(region -> sizes.append(String.format("%s %d files %.0f KB, ", region,
                files.keySet().stream().filter(name -> name.startsWith(region + "/")).count(),
                files.entrySet().stream().filter(file -> file.getKey().startsWith(region + "/"))
                        .mapToInt(file -> file.getValue().length).sum() / 1e3)));
        return sizes.substring(0, sizes.length() - 2);
    }

    private static byte[] gzip(byte[] content) {
        ByteArrayOutputStream gzipped = new ByteArrayOutputStream(content.length);
        try (OutputStream out = new BestGzipOutputStream(gzipped)) {
            out.write(content);
        } catch (IOException e) {
            throw new UncheckedIOException("Gzip in memory failed", e);
        }
        return gzipped.toByteArray();
    }
}
