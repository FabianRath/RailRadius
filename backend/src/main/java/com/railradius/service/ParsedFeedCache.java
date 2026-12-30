package com.railradius.service;

import com.railradius.util.ContentVersion;
import com.railradius.util.FeedFiles;
import com.railradius.util.PartFiles;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Keeps every parsed feed in {@code parsed/} beside the zips, so that a load parses only the feeds of which something
 * changed (#417). A file is named by its feed's {@link FeedKey}. Whatever is wrong or in doubt, the feed is parsed as
 * if nothing were kept: a stale feed would put wrong trains into the store without any error. Several loads may use one
 * directory at once.
 */
@Component
@Slf4j
class ParsedFeedCache {

    static final String FOLDER = "parsed";
    private static final String SUFFIX = ".feed";
    // <source>-<key>.feed, or while it is written <source>-<key>.feed.<process>-<thread>.part
    private static final Pattern FILE_NAME = Pattern.compile("(.+)-[0-9a-f]{64}\\.feed(\\.[0-9]+-[0-9]+\\.part)?");
    // Two, so that going back and forth between two versions of the code or the rules parses once each
    private static final int FILES_PER_SOURCE = 2;
    // An older one was left by a load that was stopped
    private static final Duration MAX_WRITE_TIME = Duration.ofHours(1);

    private final Supplier<FeedKey.Code> onDisk;
    // What the app parses with; null if nothing is kept
    private final FeedKey.Code atStart;

    @Autowired
    ParsedFeedCache(@Value("${railradius.gtfs.keep-parsed-feeds:false}") boolean keep) {
        // Not as method references, which would load FeedKey: with keep false nothing of the cache may run
        this(keep ? () -> FeedKey.Code.onDisk() : null,
                keep ? Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()) : null);
    }

    /**
     * onDisk: the code and rules as they are now, asked again and again; null to keep nothing.
     * javaStarted: a file of the parse written after it may not be what Java has loaded.
     */
    ParsedFeedCache(Supplier<FeedKey.Code> onDisk, Instant javaStarted) {
        this.onDisk = onDisk;
        this.atStart = onDisk == null ? null : codeAtStart(javaStarted);
    }

    /** Parses every feed and keeps none. */
    static ParsedFeedCache off() {
        return new ParsedFeedCache(null, null);
    }

    private FeedKey.Code codeAtStart(Instant javaStarted) {
        try {
            FeedKey.Code code = onDisk.get();
            FeedKey.Code.loadClasses();
            // Asked last, so that a change up to now shows
            if (!FeedKey.Code.changedSince(javaStarted)) return code;
            log.warn("Every feed is parsed and none is kept: the code or rules changed while the app was starting");
        } catch (RuntimeException | LinkageError e) {
            // LinkageError: a class of the parse that can't be loaded must not keep the app from serving its store
            log.warn("Every feed is parsed and none is kept: the code and rules of the parse can't be read", e);
        }
        return null;
    }

    /** One load's view of the cache, for the zips of the directory; the build day decides which feeds have expired. */
    Load startLoad(Path gtfsDirectory, int buildDay) {
        return new Load(gtfsDirectory.resolve(FOLDER), buildDay);
    }

    /** Parses a feed from its zip. */
    interface Parser {
        ParsedFeed parse() throws IOException;
    }

    /** A zip's content, and what a replacement changes even if the content returns; fileKey is null on Windows. */
    private record ZipState(long sizeBytes, FileTime modified, FileTime created, Object fileKey, byte[] hash) {

        static ZipState of(Path zip) throws IOException {
            // Attributes first, so that a change during the hashing shows
            BasicFileAttributes attributes = Files.readAttributes(zip, BasicFileAttributes.class);
            return new ZipState(attributes.size(), attributes.lastModifiedTime(), attributes.creationTime(),
                    attributes.fileKey(), ContentVersion.sha256(List.of(zip)));
        }

        /** False also for a zip that is gone by now: the feed parsed from it is still the load's. */
        boolean isStill(Path zip) {
            try {
                ZipState now = of(zip);
                return sizeBytes == now.sizeBytes && modified.equals(now.modified) && created.equals(now.created)
                        && Objects.equals(fileKey, now.fileKey) && Arrays.equals(hash, now.hash);
            } catch (IOException e) {
                return false;
            }
        }
    }

    final class Load {

        private final Path directory;
        private final int buildDay;
        private final AtomicBoolean codeChanged = new AtomicBoolean();
        private final AtomicInteger reused = new AtomicInteger();
        private final boolean usesCache;

        private Load(Path directory, int buildDay) {
            this.directory = directory;
            this.buildDay = buildDay;
            this.usesCache = atStart != null && runsOnCodeOnDisk();
        }

        /** The feed as parsed now, or as an earlier load kept it; safe to call from several threads. */
        ParsedFeed feed(File zip, String source, Parser parser) throws IOException {
            if (!usesCache) return parser.parse();
            ZipState state;
            byte[] key;
            try {
                state = ZipState.of(zip.toPath());
                key = FeedKey.of(atStart, source, state.hash());
            } catch (IOException e) {
                // Parsing it says what is wrong with the zip
                return parser.parse();
            }
            Path file = directory.resolve(source + "-" + HexFormat.of().formatHex(key) + SUFFIX);
            Optional<ParsedFeedFile.Entry> kept = kept(file, key);
            if (kept.isPresent()) return reuse(zip, file, kept.get());
            return parseAndKeep(zip, state, file, key, parser);
        }

        private Optional<ParsedFeedFile.Entry> kept(Path file, byte[] key) {
            try {
                return ParsedFeedFile.read(file, key).filter(entry -> entry.feed().days().contains(buildDay));
            } catch (NoSuchFileException e) {
                return Optional.empty();
            } catch (IOException | RuntimeException e) {
                log.warn("Parsed feed {} is not usable, so its zip is parsed: {}", file, e.toString());
                return Optional.empty();
            }
        }

        private ParsedFeed reuse(File zip, Path file, ParsedFeedFile.Entry entry) {
            reused.incrementAndGet();
            markUsed(file);
            log.info("Not parsed again, as nothing changed since {}: {} ({} trips)", entry.parsedAt(), zip.getName(),
                    entry.feed().trips().columns().tripCount());
            // Under the loggers that warned at the parse
            entry.warnings().forEach(warning ->
                    LoggerFactory.getLogger(warning.logger()).warn("{}", warning.message()));
            return entry.feed();
        }

        private ParsedFeed parseAndKeep(File zip, ZipState before, Path file, byte[] key, Parser parser)
                throws IOException {
            FeedWarnings warnings = FeedWarnings.collect();
            ParsedFeed feed;
            try {
                feed = parser.parse();
            } finally {
                warnings.stop();
            }
            if (warnings.hasError()) return feed;
            if (before.isStill(zip.toPath()) && runsOnCodeOnDisk()) {
                keep(file, key, new ParsedFeedFile.Entry(feed, Instant.now(), warnings.warnings()));
            } else {
                log.warn("Parsed feed of {} not kept: the zip or the app's code changed while it was parsed",
                        zip.getName());
            }
            return feed;
        }

        /** Once it doesn't, it doesn't for the rest of the load. */
        private boolean runsOnCodeOnDisk() {
            if (codeChanged.get()) return false;
            try {
                if (atStart.equals(onDisk.get())) return true;
            } catch (RuntimeException | LinkageError e) {
                log.debug("Code and rules not readable", e);
            }
            if (codeChanged.compareAndSet(false, true)) {
                log.warn("The app's code or rules changed on disk since it started: until it is started again, no "
                        + "parsed feed is kept");
            }
            return false;
        }

        /** Never leaves half a file under the name: written beside it, then renamed. */
        private void keep(Path file, byte[] key, ParsedFeedFile.Entry entry) {
            // Not PartFiles.partOf: of this process and thread alone, as another load may write the same feed
            Path part = file.resolveSibling(file.getFileName() + "." + ProcessHandle.current().pid() + "-"
                    + Thread.currentThread().threadId() + PartFiles.SUFFIX);
            try {
                Files.createDirectories(directory);
                ParsedFeedFile.write(part, key, entry);
                PartFiles.moveOver(part, file);
            } catch (IOException | RuntimeException e) {
                log.warn("Parsed feed {} not kept: {}", file, e.toString());
                delete(part);
            }
        }

        /**
         * After all feeds: deletes what no later load needs, which is the feeds without a zip here, all but the last
         * used of each source, and what stopped loads left half written.
         */
        void finish(File[] zips) {
            if (!usesCache) return;
            log.info("{} of {} feeds were not parsed again, as they are kept in {}", reused.get(), zips.length,
                    directory);
            if (!Files.isDirectory(directory)) return;
            List<String> sources = Arrays.stream(zips).map(zip -> FeedFiles.source(zip.getName())).toList();
            try (Stream<Path> files = Files.list(directory)) {
                Map<String, List<Path>> bySource = files.filter(file -> !sourceOf(file).isEmpty())
                        .collect(Collectors.groupingBy(ParsedFeedCache::sourceOf));
                bySource.forEach((source, ofSource) -> ofSource.stream()
                        .filter(file -> file.toString().endsWith(SUFFIX))
                        .sorted(Comparator.comparing(ParsedFeedCache::lastUsed).reversed())
                        .skip(sources.contains(source) ? FILES_PER_SOURCE : 0)
                        .forEach(ParsedFeedCache::delete));
                bySource.values().stream().flatMap(List::stream)
                        .filter(file -> file.toString().endsWith(PartFiles.SUFFIX))
                        .filter(file -> lastUsed(file).toInstant().isBefore(Instant.now().minus(MAX_WRITE_TIME)))
                        .forEach(ParsedFeedCache::delete);
            } catch (IOException | UncheckedIOException e) {
                log.warn("Parsed feeds in {} not cleaned up: {}", directory, e.toString());
            }
        }
    }

    private static void markUsed(Path file) {
        try {
            Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
        } catch (IOException e) {
            // It was read, which is what counts
            log.debug("Not marked as used: {}", file, e);
        }
    }

    /** Empty for a file that is none of the cache's. */
    private static String sourceOf(Path file) {
        Matcher name = FILE_NAME.matcher(file.getFileName().toString());
        return name.matches() ? name.group(1) : "";
    }

    /** The oldest time if the file is gone by now. */
    private static FileTime lastUsed(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            // Another load reads it; a later clean-up deletes it
            log.debug("Not deleted: {}", file, e);
        }
    }
}
