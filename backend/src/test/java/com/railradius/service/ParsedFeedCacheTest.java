package com.railradius.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.railradius.model.Station;
import com.railradius.util.FeedFiles;
import com.railradius.util.ResourceLines.HeadedLine;
import org.assertj.core.api.recursive.comparison.RecursiveComparisonConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIOException;

/** That a feed kept from an earlier load is the one parsing would give, and is used only while it is. */
// Reads the log of FeedReader, which every class that loads feeds writes to
@Isolated
class ParsedFeedCacheTest {

    private static final int TODAY = (int) GtfsTestFixtures.TODAY.toEpochDay();
    private static final FileTime ZIP_TIME = FileTime.from(Instant.parse("2026-01-01T00:00:00Z"));
    private static final FeedKey.Code CODE = FeedKey.Code.onDisk();

    private final FeedReader parser = new FeedReader(new GtfsStopLoader());
    private final AtomicReference<FeedKey.Code> code = new AtomicReference<>(CODE);

    @TempDir
    Path dir;
    private Path zips;
    private Path kept;

    @BeforeEach
    void folders() throws IOException {
        zips = Files.createDirectories(dir.resolve("gtfs"));
        kept = zips.resolve(ParsedFeedCache.FOLDER);
    }

    /** A zip of the mini feed with every file changed by edit, always with the same time. */
    private File zip(String feedFolder, String source, UnaryOperator<String> edit) throws IOException {
        Path folder = Files.createDirectories(dir.resolve("edited").resolve(source));
        try (Stream<Path> files = Files.list(GtfsTestFixtures.resource("gtfs-mini/" + feedFolder))) {
            for (Path file : files.toList()) {
                Files.writeString(folder.resolve(file.getFileName()), edit.apply(Files.readString(file)));
            }
        }
        Path zip = zips.resolve(FeedFiles.zipName(source));
        GtfsTestFixtures.zipFolder(folder, zip);
        Files.setLastModifiedTime(zip, ZIP_TIME);
        return zip.toFile();
    }

    private File zip(String source) throws IOException {
        return zip(source, source, UnaryOperator.identity());
    }

    /** The zip rewritten without compression, so that a text of the same length gives a zip of the same size. */
    private static File stored(File zip) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipFile in = new ZipFile(zip)) {
            for (ZipEntry entry : Collections.list(in.entries())) {
                entries.put(entry.getName(), in.getInputStream(entry).readAllBytes());
            }
        }
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip.toPath()))) {
            out.setLevel(Deflater.NO_COMPRESSION);
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                ZipEntry stored = new ZipEntry(entry.getKey());
                stored.setTime(ZIP_TIME.toMillis());
                out.putNextEntry(stored);
                out.write(entry.getValue());
            }
        }
        Files.setLastModifiedTime(zip.toPath(), ZIP_TIME);
        return zip;
    }

    private record Read(ParsedFeed feed, boolean parsed) {}

    private ParsedFeedCache cache() {
        return new ParsedFeedCache(code::get, Instant.now());
    }

    /** One feed as a load that starts now gets it. */
    private Read read(File zip, int day) throws IOException {
        ParsedFeedCache.Load load = cache().startLoad(zips, day);
        return read(load, zip, day, () -> {});
    }

    private Read read(ParsedFeedCache.Load load, File zip, int day, Runnable afterParse) throws IOException {
        AtomicBoolean parsed = new AtomicBoolean();
        String source = FeedFiles.source(zip.getName());
        ParsedFeed feed = load.feed(zip, source, () -> {
            parsed.set(true);
            ParsedFeed result = parser.read(zip, source, day);
            afterParse.run();
            return result;
        });
        return new Read(feed, parsed.get());
    }

    private boolean parses(File zip) throws IOException {
        return read(zip, TODAY).parsed();
    }

    private List<Path> keptFiles() throws IOException {
        if (!Files.isDirectory(kept)) return List.of();
        try (Stream<Path> files = Files.list(kept)) {
            return files.sorted().toList();
        }
    }

    private static void assertSame(ParsedFeed actual, ParsedFeed expected, String feed) {
        assertThat(actual).as(feed).usingRecursiveComparison(RecursiveComparisonConfiguration.builder()
                .withStrictTypeChecking(true)
                // NaN is what a feed may give as a position
                .withComparatorForType(Double::compare, Double.class).build()).isEqualTo(expected);
        // Compared by identity, which equal content would hide
        for (int trip = 0; trip < expected.trips().columns().tripCount(); trip++) {
            assertThat(actual.trips().columns().days(trip) == ServiceDays.EVERY_DAY).as(feed)
                    .isEqualTo(expected.trips().columns().days(trip) == ServiceDays.EVERY_DAY);
        }
        // Order counts where the network adds names
        assertThat(List.copyOf(actual.translatedNames().keySet())).as(feed)
                .isEqualTo(List.copyOf(expected.translatedNames().keySet()));
        actual.translatedNames().forEach((id, names) -> assertThat(List.copyOf(names)).as(feed + " " + id)
                .isEqualTo(List.copyOf(expected.translatedNames().get(id))));
    }

    private static List<String> miniFeeds() throws IOException {
        try (Stream<Path> folders = Files.list(GtfsTestFixtures.resource("gtfs-mini"))) {
            return folders.filter(Files::isDirectory).map(folder -> folder.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void everyMiniFeedReadBackIsTheOneThatParsingGives() throws IOException {
        int stations = 0;
        for (String folder : miniFeeds()) {
            File zip = zip(folder, folder, UnaryOperator.identity());
            Read first = read(zip, TODAY);
            Read second = read(zip, TODAY);

            assertThat(second.parsed()).as(folder).isEqualTo(first.feed().trips() == FeedTrips.NONE);
            assertSame(second.feed(), parser.read(zip, folder, TODAY), folder);
            // Set only after the parse, and not kept in the file (Station)
            assertThat(second.feed().trips().stations()).extracting(Station::getRegion).containsOnlyNulls();
            stations += second.feed().trips().stations().size();
        }
        assertThat(stations).isGreaterThan(100);
    }

    // The store is built from these values alone
    @Test
    void oddValuesSurviveTheFile() throws IOException {
        File zip = zip("alpha", "alpha", text -> text.replaceFirst("(?m)^(\\w+,[^,\n]+,)[0-9.]+,", "$1NaN,"));
        read(zip, TODAY);

        Read second = read(zip, TODAY);

        assertThat(second.parsed()).isFalse();
        assertSame(second.feed(), parser.read(zip, "alpha", TODAY), "alpha");
    }

    @Test
    void aZipWithOtherContentOfTheSameSizeAndTimeIsParsedAgain() throws IOException {
        File zip = stored(zip("alpha"));
        parses(zip);
        long size = zip.length();

        stored(zip("alpha", "alpha", text -> text.replace("Alpha", "Alphb")));

        assertThat(zip.length()).isEqualTo(size);
        assertThat(parses(zip)).isTrue();
        assertThat(parses(zip)).isFalse();
    }

    @Test
    void theSameZipUnderAnotherSourceIsAnotherFeed() throws IOException {
        parses(zip("alpha"));

        assertThat(parses(zip("alpha", "other", UnaryOperator.identity()))).isTrue();
    }

    @Test
    void otherCodeIsParsedAgain() throws IOException {
        File zip = zip("alpha");
        parses(zip);

        code.set(new FeedKey.Code(CODE.version() + " changed", CODE.rules()));
        assertThat(parses(zip)).isTrue();
        code.set(CODE);
        assertThat(parses(zip)).isFalse();
    }

    private static FeedKey.Code withRule(String file, HeadedLine line) {
        Map<String, List<HeadedLine>> rules = new HashMap<>(CODE.rules());
        rules.put(file, Stream.concat(rules.get(file).stream(), Stream.of(line)).toList());
        return new FeedKey.Code(CODE.version(), rules);
    }

    private static byte[] key(FeedKey.Code with, String source) {
        return FeedKey.of(with, source, new byte[32]);
    }

    @Test
    void aRuleLineCountsForTheFeedsItNamesAndOneOfAnotherFormForAll() {
        assertThat(CODE.rules()).hasSize(FeedKey.RULE_FILES.size());
        for (String file : FeedKey.RULE_FILES) {
            for (String line : List.of("alpha;x;y", "other,alpha;x;y", " alpha ;x;y")) {
                FeedKey.Code added = withRule(file, new HeadedLine("Heading", line));
                assertThat(key(added, "alpha")).as(file + " " + line).isNotEqualTo(key(CODE, "alpha"));
                assertThat(key(added, "beta")).as(file + " " + line).isEqualTo(key(CODE, "beta"));
                assertThat(key(added, "alpha")).as(file + " heading")
                        .isNotEqualTo(key(withRule(file, new HeadedLine("Other", line)), "alpha"));
            }
            assertThat(key(withRule(file, new HeadedLine(null, "*;x")), "beta")).as(file)
                    .isNotEqualTo(key(CODE, "beta"));
        }
    }

    @Test
    void aFeedWithinItsCalendarHoldsUntilItsLastDayAndAnExpiredOneForItsDayOnly() throws IOException {
        File zip = zip("theta");
        ParsedFeed feed = read(zip, TODAY).feed();
        int lastDay = (int) feed.timespan().orElseThrow().validity().lastDay().toEpochDay();

        assertThat(read(zip, TODAY - 30).parsed()).isFalse();
        assertThat(read(zip, lastDay).parsed()).isFalse();
        assertThat(read(zip, lastDay + 1).parsed()).isTrue();
        assertThat(read(zip, lastDay + 1).parsed()).isFalse();
        assertThat(read(zip, lastDay + 2).parsed()).isTrue();
        assertThat(read(zip, TODAY).parsed()).isTrue();
    }

    // Trips without calendar days move by the build day's clock difference
    @Test
    void aFeedAbroadWithATripWithoutCalendarHoldsForTheDayOfTheParseOnly() throws IOException {
        File zip = zip("testamerica");
        parses(zip);

        assertThat(parses(zip)).isFalse();
        assertThat(read(zip, TODAY + 1).parsed()).isTrue();
    }

    @Test
    void whatIsKeptForADayIsWhatParsingGivesOnIt() throws IOException {
        for (String folder : miniFeeds()) {
            File zip = zip(folder, folder, UnaryOperator.identity());
            ParsedFeed feed = parser.read(zip, folder, TODAY);
            for (int day = TODAY - 20; day < TODAY + 800; day += 13) {
                if (!feed.days().contains(day)) continue;
                assertSame(parser.read(zip, folder, day), feed, folder + " " + LocalDate.ofEpochDay(day));
            }
        }
    }

    @Test
    void warningsAreKeptAndLoggedAgainUnderTheirLogger() throws IOException {
        File zip = zip("testamerica");
        Logger logger = (Logger) LoggerFactory.getLogger(FeedReader.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        List<String> parsed;
        List<String> reused;
        try {
            // Off while it is parsed: the warnings are collected whatever the level
            parses(zip);
            logger.addAppender(logged);
            logger.setAdditive(false);
            logger.setLevel(Level.WARN);
            parser.read(zip, "testamerica", TODAY);
            parsed = warnings(logged);
            logged.list.clear();
            assertThat(parses(zip)).isFalse();
            reused = warnings(logged);
        } finally {
            logger.detachAppender(logged);
            logger.setAdditive(true);
            logger.setLevel(null);
        }

        assertThat(parsed).anyMatch(warning -> warning.contains("have no service"));
        assertThat(reused).isEqualTo(parsed);
    }

    private static List<String> warnings(ListAppender<ILoggingEvent> logged) {
        return logged.list.stream().filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void aDamagedFileIsParsedAgainAndReplaced() throws IOException {
        File zip = zip("alpha");
        ParsedFeed feed = read(zip, TODAY).feed();
        Path file = keptFiles().getFirst();
        byte[] good = Files.readAllBytes(file);
        List<byte[]> damaged = new ArrayList<>();
        for (int at = 0; at < good.length; at += 41) {
            damaged.add(Arrays.copyOf(good, at));
            byte[] flipped = good.clone();
            flipped[at] ^= 0x10;
            damaged.add(flipped);
        }
        damaged.add(Arrays.copyOf(good, good.length + 8));

        for (byte[] bytes : damaged) {
            Files.write(file, bytes);
            Read read = read(zip, TODAY);
            assertThat(read.parsed()).isTrue();
            assertSame(read.feed(), feed, "alpha");
            assertThat(parses(zip)).isFalse();
        }
    }

    // A changed byte in a value that is still a value: only the checksum tells
    @Test
    void aChangedNameInTheFileIsNotServed() throws IOException {
        File zip = zip("alpha");
        parses(zip);
        Path file = keptFiles().getFirst();
        String bytes = Files.readString(file, StandardCharsets.ISO_8859_1);
        assertThat(bytes).contains("Alpha");
        Files.writeString(file, bytes.replaceFirst("Alpha", "Alphb"), StandardCharsets.ISO_8859_1);

        assertThat(parses(zip)).isTrue();
    }

    @Test
    void theFileOfAnotherFeedUnderTheNameIsNotServed() throws IOException {
        File alpha = zip("alpha");
        parses(alpha);
        Path alphaFile = keptFiles().getFirst();
        parses(zip("beta"));
        Path betaFile = keptFiles().get(1);
        Files.write(alphaFile, Files.readAllBytes(betaFile));

        assertThat(parses(alpha)).isTrue();
    }

    // Writing it fails halfway, as joined trips can't be kept: nothing may stay under any name
    @Test
    void aFileThatCannotBeWrittenToItsEndIsNotLeftBehind() throws IOException {
        File zip = zip("alpha");
        ParsedFeedCache.Load load = cache().startLoad(zips, TODAY);

        ParsedFeed served = load.feed(zip, "alpha", () -> {
            ParsedFeed feed = parser.read(zip, "alpha", TODAY);
            feed.trips().columns().setLegRouteNames(0, List.of("RE"));
            return feed;
        });

        assertThat(served.trips().columns().tripCount()).isPositive();
        assertThat(keptFiles()).isEmpty();
    }

    private interface Change {
        void apply() throws IOException;
    }

    /** What a load keeps of the zip when it changes right after its parse. */
    private List<Path> keptWhenChanged(File zip, Change change) throws IOException {
        read(cache().startLoad(zips, TODAY), zip, TODAY, () -> {
            try {
                change.apply();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        return keptFiles();
    }

    @Test
    void aZipWithOtherContentOfTheSameSizeAndTimeAfterItsParseIsNotKept() throws IOException {
        File zip = stored(zip("alpha"));
        long sizeBytes = zip.length();

        assertThat(keptWhenChanged(zip,
                () -> stored(zip("alpha", "alpha", text -> text.replace("Alpha", "Alphb"))))).isEmpty();
        assertThat(zip).hasSize(sizeBytes);
    }

    // Swapped out and back during the parse, which may have read the other one
    @Test
    void aZipWithTheSameContentButAnotherTimeAfterItsParseIsNotKept() throws IOException {
        File zip = zip("alpha");

        assertThat(keptWhenChanged(zip, () -> Files.setLastModifiedTime(zip.toPath(), FileTime.from(Instant.now()))))
                .isEmpty();
    }

    @Test
    void anEntryCountsAsUsedWhenALoadTakesIt() throws IOException {
        File zip = zip("alpha");
        parses(zip);
        Path entry = keptFiles().getFirst();
        Files.setLastModifiedTime(entry, ZIP_TIME);

        assertThat(parses(zip)).isFalse();
        assertThat(Files.getLastModifiedTime(entry)).isGreaterThan(ZIP_TIME);
    }

    @Test
    void aZipThatChangesWhileItIsParsedIsNotKept() throws IOException {
        assertThat(keptWhenChanged(zip("alpha"),
                () -> zip("alpha", "alpha", text -> text.replace("Alpha", "Alphb")))).isEmpty();
    }

    @Test
    void codeThatChangedSinceTheStartIsNeitherKeptNorServed() throws IOException {
        File zip = zip("alpha");
        parses(zip);
        ParsedFeedCache cache = cache();
        FeedKey.Code changed = new FeedKey.Code(CODE.version() + " changed", CODE.rules());

        code.set(changed);
        assertThat(read(cache.startLoad(zips, TODAY), zip, TODAY, () -> {}).parsed()).isTrue();
        assertThat(keptFiles()).hasSize(1);

        code.set(CODE);
        File beta = zip("beta");
        read(cache.startLoad(zips, TODAY), beta, TODAY, () -> code.set(changed));
        assertThat(keptFiles()).hasSize(1);
    }

    @Test
    void codeThatCannotBeReadKeepsNothing() throws IOException {
        File zip = zip("alpha");
        List<Supplier<FeedKey.Code>> unreadable = List.of(() -> {
            throw new UncheckedIOException(new IOException("gone"));
        }, () -> {
            throw new ExceptionInInitializerError("a static block of a parse class failed");
        });

        for (Supplier<FeedKey.Code> code : unreadable) {
            ParsedFeedCache cache = new ParsedFeedCache(code, Instant.now());
            assertThat(read(cache.startLoad(zips, TODAY), zip, TODAY, () -> {}).parsed()).isTrue();
        }
        assertThat(kept).doesNotExist();
    }

    // Java may have loaded a class of the parse before the change, and would not run what the key names
    @Test
    void codeWrittenAfterJavaStartedKeepsNothing() throws IOException {
        File zip = zip("alpha");

        ParsedFeedCache cache = new ParsedFeedCache(code::get, Instant.EPOCH);

        assertThat(read(cache.startLoad(zips, TODAY), zip, TODAY, () -> {}).parsed()).isTrue();
        assertThat(kept).doesNotExist();
    }

    // As the update center does when a load runs: the old zip to previous/, the new one in its place
    private void replace(File zip, String text) {
        try {
            Path previous = Files.createDirectories(zips.resolve("previous"));
            Files.move(zip.toPath(), previous.resolve(zip.getName()), StandardCopyOption.REPLACE_EXISTING);
            zip("alpha", "alpha", content -> content.replace("Alpha", text));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void aZipReplacedBeforeItsParseGivesTheNewFeedAndKeepsNothing() throws IOException {
        File zip = zip("alpha");
        ParsedFeedCache.Load load = cache().startLoad(zips, TODAY);

        ParsedFeed served = load.feed(zip, "alpha", () -> {
            replace(zip, "Omega");
            return parser.read(zip, "alpha", TODAY);
        });

        assertSame(served, parser.read(zip, "alpha", TODAY), "the new zip");
        assertThat(keptFiles()).isEmpty();
        assertThat(parses(zip)).isTrue();
    }

    // Also the moment between the update center's two moves, when there is no zip
    @Test
    void aZipTakenAwayOnceItIsParsedStillGivesItsFeedAndKeepsNothing() throws IOException {
        File zip = zip("alpha");
        ParsedFeed expected = parser.read(zip, "alpha", TODAY);
        ParsedFeedCache.Load load = cache().startLoad(zips, TODAY);

        Read read = read(load, zip, TODAY, () -> assertThat(zip.delete()).isTrue());

        assertSame(read.feed(), expected, "alpha");
        assertThat(keptFiles()).isEmpty();
    }

    @Test
    void switchedOffTheZipIsNotEvenHashed() throws IOException {
        ParsedFeed feed = ParsedFeed.unusable(List.of());

        assertThat(ParsedFeedCache.off().startLoad(zips, TODAY)
                .feed(zips.resolve("gtfs_missing.zip").toFile(), "missing", () -> feed)).isSameAs(feed);
    }

    @Test
    void switchedOffNothingIsWritten() throws IOException {
        File zip = zip("alpha");

        ParsedFeedCache.Load load = new ParsedFeedCache(false).startLoad(zips, TODAY);

        assertThat(read(load, zip, TODAY, () -> {}).parsed()).isTrue();
        assertThat(kept).doesNotExist();
    }

    @Test
    void aFailedParseAndAFeedWithAnErrorAreNotKept() throws IOException {
        File noStops = zip("alpha", "alpha", text -> text.startsWith("stop_id") ? "stop_id\n" : text);
        File broken = zips.resolve("gtfs_broken.zip").toFile();
        Files.writeString(broken.toPath(), "no zip");

        assertThat(parses(noStops)).isTrue();
        assertThat(parses(noStops)).isTrue();
        assertThatIOException().isThrownBy(() -> parses(broken));
        assertThat(keptFiles()).isEmpty();
    }

    @Test
    void cleaningUpKeepsTheLastTwoOfEachFeedThatHasAZip() throws IOException {
        File alpha = zip("alpha");
        File beta = zip("beta");
        parses(beta);
        for (int version = 1; version <= 4; version++) {
            code.set(new FeedKey.Code(CODE.version() + " " + version, CODE.rules()));
            parses(alpha);
        }
        code.set(CODE);
        Path foreign = Files.writeString(kept.resolve("notes.txt"), "mine");
        String name = "gamma-" + "0".repeat(64) + ".feed.1-2.part";
        Path stale = Files.writeString(kept.resolve(name), "half");
        Files.setLastModifiedTime(stale, FileTime.from(Instant.now().minus(Duration.ofHours(2))));
        Path fresh = Files.writeString(kept.resolve(name.replace("1-2", "3-4")), "half");

        cache().startLoad(zips, TODAY).finish(new File[] {alpha});

        assertThat(keptFiles()).contains(foreign, fresh).doesNotContain(stale)
                .filteredOn(file -> file.toString().endsWith(".feed"))
                .extracting(file -> file.getFileName().toString().split("-")[0]).containsExactly("alpha", "alpha");
    }

    @Test
    void aSecondLoadParsesNothingAndBuildsTheSameNetwork() throws IOException {
        for (String feed : List.of("alpha", "beta", "gamma", "germany", "testamerica", "testjapan")) zip(feed);
        BinaryCacheStore.BinaryCacheData without = load(Optional.empty());
        BinaryCacheStore.BinaryCacheData filling = load(Optional.of(new ParsedFeedCache(true)));
        assertThat(keptFiles()).hasSize(6);

        BinaryCacheStore.BinaryCacheData full = load(Optional.of(new ParsedFeedCache(true)));

        assertThat(filling).usingRecursiveComparison().isEqualTo(without);
        assertThat(full).usingRecursiveComparison().isEqualTo(without);
        // An update between two loads of one running app
        replace(zips.resolve("gtfs_alpha.zip").toFile(), "Omega");
        ParsedFeedCache cache = new ParsedFeedCache(true);
        BinaryCacheStore.BinaryCacheData updated = load(Optional.of(cache));
        assertThat(updated).usingRecursiveComparison().isEqualTo(load(Optional.empty())).isNotEqualTo(without);
        assertThat(load(Optional.of(cache))).usingRecursiveComparison().isEqualTo(updated);
    }

    private BinaryCacheStore.BinaryCacheData load(Optional<ParsedFeedCache> cache) {
        GtfsFeedLoader loader = new GtfsFeedLoader(Runnable::run, cache);
        RailNetwork network = new RailNetwork();
        loader.loadDirectory(zips, network, new GtfsLoadProgress(), TODAY);
        return network.servedData(TODAY);
    }
}
