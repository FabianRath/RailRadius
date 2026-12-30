package com.railradius.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.railradius.util.ResourceLines;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * That {@link FeedKey} names all a parse depends on. What it can't name, such as the clock or another setting, the
 * parse must not read; a parse that starts to must put it in the key first.
 */
// Reads the log of ParsedFeedCache, which other classes write to
@Isolated
class FeedKeyTest {

    private static final String APP = "com.railradius.";
    private static final String CLASS_SUFFIX = ".class";
    private static final Pattern FORBIDDEN_CALL = Pattern.compile(
            "java/lang/System\\.(getProperty|getenv|getProperties|currentTimeMillis|nanoTime)"
            + "|java/lang/(Boolean\\.getBoolean|Integer\\.getInteger|Long\\.getLong|Class\\.forName)"
            + "|java/lang/(management/.*|Runtime\\..*|ProcessHandle\\..*)"
            + "|java/time/\\w+\\.now|java/time/Clock\\..*|java/time/ZoneId\\.systemDefault"
            + "|java/util/(Locale\\.getDefault|TimeZone\\..*|Calendar\\..*|GregorianCalendar\\..*|Date\\..*)"
            + "|java/text/(SimpleDateFormat|DateFormat)\\..*"
            + "|java/util/(Random\\..*|UUID\\.randomUUID|concurrent/ThreadLocalRandom\\..*)|java/lang/Math\\.random"
            + "|java/nio/charset/Charset\\.defaultCharset|java/net/.*|org/springframework/core/env/.*");
    // The zip is all a parse reads besides its resources
    private static final Pattern OTHER_FILE = Pattern.compile(
            "java/nio/file/(Files\\..*|Paths\\.get|Path\\.of)"
            + "|java/io/(File|FileInputStream|FileReader|RandomAccessFile)\\..*");
    private static final Pattern DIRECT_LOG = Pattern.compile("org/slf4j/Logger\\.(warn|error|atWarn|atError)");
    // A parse on several threads would lose warnings (FeedWarnings)
    private static final Pattern OTHER_THREAD = Pattern.compile(
            ".*\\.(parallel|parallelStream|submit|execute|supplyAsync|runAsync|startVirtualThread)"
                    + "|com/railradius/util/Step\\..*|java/lang/Thread\\.(start|ofVirtual|ofPlatform)");

    private final Set<String> parseFiles = files(FeedReader.class);

    private static Set<String> files(Class<?> root) {
        Set<String> files = new TreeSet<>();
        try {
            CodeVersion.collect(root, files, new TreeSet<>());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    private List<Class<?>> parseClasses() throws ClassNotFoundException {
        List<Class<?>> classes = new ArrayList<>();
        for (String file : parseFiles) {
            if (!file.endsWith(CLASS_SUFFIX)) continue;
            classes.add(Class.forName(file.substring(0, file.length() - CLASS_SUFFIX.length()).replace('/', '.')));
        }
        return classes;
    }

    @Test
    void parsingEveryMiniFeedUsesNoClassOrResourceOutsideTheKey(@TempDir Path dir) throws Exception {
        RecordingLoader loader = new RecordingLoader();
        Class<?> parserClass = loader.loadClass(FeedReader.class.getName());
        Class<?> stopLoaderClass = loader.loadClass(GtfsStopLoader.class.getName());
        Constructor<?> newStopLoader = stopLoaderClass.getDeclaredConstructor();
        newStopLoader.setAccessible(true);
        Constructor<?> newParser = parserClass.getDeclaredConstructor(stopLoaderClass);
        newParser.setAccessible(true);
        Object parser = newParser.newInstance(newStopLoader.newInstance());
        Method readFeed = parserClass.getDeclaredMethod("read", File.class, String.class, int.class);
        readFeed.setAccessible(true);
        try (Stream<Path> feeds = Files.list(GtfsTestFixtures.resource("gtfs-mini"))) {
            for (Path feed : feeds.filter(Files::isDirectory).toList()) {
                String source = feed.getFileName().toString();
                File zip = dir.resolve("gtfs_" + source + ".zip").toFile();
                GtfsTestFixtures.zipFolder(feed, zip.toPath());
                readFeed.invoke(parser, zip, source, (int) GtfsTestFixtures.TODAY.toEpochDay());
            }
        }

        assertThat(loader.classes).hasSizeGreaterThan(40).isSubsetOf(parseFiles);
        assertThat(loader.resources).hasSizeGreaterThanOrEqualTo(FeedKey.RULE_FILES.size()).isSubsetOf(parseFiles);
    }

    // Keeping is off on a server, which serves a finished store: nothing of the cache may run there
    @Test
    void switchedOffNothingOfTheCacheRunsAndNothingIsLogged(@TempDir Path dir) throws Exception {
        RecordingLoader loader = new RecordingLoader();
        Class<?> cacheClass = loader.loadClass(ParsedFeedCache.class.getName());
        Constructor<?> newCache = cacheClass.getDeclaredConstructor(boolean.class);
        newCache.setAccessible(true);
        Logger logger = (Logger) LoggerFactory.getLogger(ParsedFeedCache.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        logger.addAppender(logged);
        logger.setLevel(Level.ALL);
        try {
            Method startLoad = cacheClass.getDeclaredMethod("startLoad", Path.class, int.class);
            startLoad.setAccessible(true);
            Object load = startLoad.invoke(newCache.newInstance(false), dir, 0);
            Method finish = load.getClass().getDeclaredMethod("finish", File[].class);
            finish.setAccessible(true);
            finish.invoke(load, (Object) new File[0]);
        } finally {
            logger.detachAppender(logged);
            logger.setLevel(null);
        }

        // Looking up the methods loads the types they name; what would hash and load the parse is none of them
        assertThat(loader.classes).doesNotContain(className(FeedKey.class),
                className(CodeVersion.class), className(FeedReader.class), className(ParsedFeedFile.class));
        assertThat(loader.resources).isEmpty();
        assertThat(logged.list).isEmpty();
        assertThat(dir).isEmptyDirectory();
    }

    private static String className(Class<?> type) {
        return type.getName().replace('.', '/') + CLASS_SUFFIX;
    }

    // Else every feed would be parsed again after a change to the merge or the search, which change often
    @Test
    void whatComesAfterTheParseIsNotInTheKey() {
        for (Class<?> root : FeedKey.CODE_ROOTS) {
            assertThat(files(root)).doesNotContainAnyElementsOf(Stream.of(RailNetwork.class, GtfsFeedLoader.class,
                            StationDeduplicator.class, StationSanity.class, TimetableStore.class,
                            BinaryCacheStore.class, StationDisplayNames.class, NativeEngine.class)
                    .map(type -> type.getName().replace('.', '/') + CLASS_SUFFIX).toList());
        }
    }

    // The parse folds names by StationNameVariants, whose alias file it never reads but the key holds whole
    @Test
    void theRuleFilesOfTheParseAreSplitByFeedAndOnlyTheAliasFileCountsForEveryFeed() {
        for (Class<?> root : FeedKey.CODE_ROOTS) {
            assertThat(files(root)).filteredOn(file -> !file.endsWith(CLASS_SUFFIX))
                    .filteredOn(file -> !FeedKey.RULE_FILES.contains(file))
                    .containsExactly("station-aliases.txt");
        }
    }

    // A line of another form counts for every feed, which is right but parses them all
    @Test
    void everyRuleLineBeginsWithTheFeedsItIsFor() {
        for (String file : FeedKey.RULE_FILES) {
            assertThat(ResourceLines.read("/" + file)).as(file)
                    .allSatisfy(line -> assertThat(line.split(";")[0]).matches("[a-z0-9._-]+( *, *[a-z0-9._-]+)* *"));
        }
    }

    @Test
    void theParseReadsNoSettingAsNoneIsInTheKey() throws ClassNotFoundException {
        List<Class<?>> classes = new ArrayList<>(parseClasses());
        classes.add(GtfsFeedLoader.class);

        assertThat(classes).flatExtracting(type -> Arrays.asList(type.getDeclaredFields()))
                .filteredOn(field -> ((Field) field).isAnnotationPresent(Value.class)).isEmpty();
    }

    // As after a fix to the cache: what was kept before it may be wrong
    @Test
    void everyClassOfTheCacheIsInTheKeyAndAnOrdinaryChangeElsewhereIsNot(@TempDir Path dir) throws Exception {
        Path classes = Path.of(FeedKey.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> own;
        try (Stream<Path> files = Files.list(classes.resolve("com/railradius/service"))) {
            own = files.map(file -> file.getFileName().toString())
                    .filter(name -> name.matches(
                            "(ParsedFeedCache|FeedKey|FeedWarnings|ParsedFeedFile)(\\$.*)?\\.class"))
                    .map(name -> "com/railradius/service/" + name).toList();
        }
        String version = versionWithOtherBytesOf(dir, null);

        assertThat(own).hasSizeGreaterThanOrEqualTo(9);
        for (String file : own) assertThat(versionWithOtherBytesOf(dir, file)).as(file).isNotEqualTo(version);
        for (Class<?> other : List.of(StationDeduplicator.class, GtfsFeedLoader.class, BinaryCacheStore.class)) {
            assertThat(versionWithOtherBytesOf(dir, className(other))).as(other.getSimpleName()).isEqualTo(version);
        }
    }

    @Test
    void theVersionOfTheCodeEndsWithAllItRunsOn() {
        assertThat(FeedKey.Code.onDisk().version())
                .contains(" on Java " + Runtime.version() + " with [", "jackson-databind")
                .endsWith(String.join(" ", "", System.getProperty("java.vm.vendor"), System.getProperty("os.arch"),
                        Locale.getDefault().toString(), Charset.defaultCharset().name(), BuildInfo.timeZonesHere()));
    }

    @Test
    void whereOnePartOfTheKeyEndsAndTheNextBeginsCounts() {
        byte[] zipHash = {1};

        assertThat(FeedKey.of(new FeedKey.Code("a", Map.of()), "bc", zipHash))
                .isNotEqualTo(FeedKey.of(new FeedKey.Code("ab", Map.of()), "c", zipHash));
    }

    // A file changed while the app starts may be hashed in one version and loaded in another
    @Test
    void theStartLoadsTheWholeParseAndAsksLastWhetherAFileChanged() throws Exception {
        // The files looked up since the last one was read or loaded
        List<String> askedLast = new ArrayList<>();
        RecordingLoader loader = new RecordingLoader() {
            @Override
            public URL getResource(String name) {
                askedLast.add(name);
                return super.getResource(name);
            }

            @Override
            public InputStream getResourceAsStream(String name) {
                InputStream in = super.getResourceAsStream(name);
                askedLast.clear();
                return in;
            }

            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                Class<?> loaded = super.loadClass(name, resolve);
                if (name.startsWith(APP)) askedLast.clear();
                return loaded;
            }
        };
        Constructor<?> newCache = loader.loadClass(ParsedFeedCache.class.getName())
                .getDeclaredConstructor(boolean.class);
        newCache.setAccessible(true);

        newCache.newInstance(true);

        assertThat(loader.classes).containsAll(parseFiles.stream().filter(f -> f.endsWith(CLASS_SUFFIX)).toList());
        assertThat(askedLast).containsAll(parseFiles).contains(className(ParsedFeedCache.class));
    }

    /** The key's version of the code when one class file, which may be null, is another by a debug name. */
    private static String versionWithOtherBytesOf(Path dir, String changedFile) throws Exception {
        RecordingLoader loader = new RecordingLoader() {
            @Override
            byte[] changed(String file, byte[] bytes) {
                if (!file.equals(changedFile)) return bytes;
                String text = new String(bytes, StandardCharsets.ISO_8859_1);
                assertThat(text).as(file).contains("SourceFile");
                return text.replace("SourceFile", "SourceFilf").getBytes(StandardCharsets.ISO_8859_1);
            }
        };
        Method onDisk = loader.loadClass(FeedKey.Code.class.getName()).getDeclaredMethod("onDisk");
        onDisk.setAccessible(true);
        Object code = onDisk.invoke(null);
        Method version = code.getClass().getDeclaredMethod("version");
        version.setAccessible(true);
        return (String) version.invoke(code);
    }

    @Test
    void theParseAsksForNoClockSettingOrOtherThreadAndWarnsThroughFeedWarnings() throws IOException {
        for (String file : parseFiles) {
            if (!file.endsWith(CLASS_SUFFIX)) continue;
            try (InputStream in = getClass().getClassLoader().getResourceAsStream(file)) {
                for (PoolEntry entry : ClassFile.of().parse(in.readAllBytes()).constantPool()) {
                    if (!(entry instanceof MemberRefEntry member)) continue;
                    String call = member.owner().asInternalName() + "." + member.name().stringValue();
                    assertThat(FORBIDDEN_CALL.matcher(call).matches()).as(file + " " + call).isFalse();
                    assertThat(OTHER_THREAD.matcher(call).matches()).as(file + " " + call).isFalse();
                    // Its file variants are for other callers
                    if (!file.endsWith("/ResourceLines.class")) {
                        assertThat(OTHER_FILE.matcher(call).matches()).as(file + " " + call).isFalse();
                    }
                    if (!file.endsWith("/FeedWarnings.class")) {
                        assertThat(DIRECT_LOG.matcher(call).matches()).as(file + " " + call).isFalse();
                    }
                }
            }
        }
    }

    // The file writes these by name: a new field would be lost without a word. ParsedFeedCacheTest fills the others
    @Test
    void theColumnsTheFileWritesAreAllTheFieldsThereAre() {
        assertThat(instanceFields(TripColumns.class)).containsExactlyInAnyOrder("tripCount", "idBytes", "idStart",
                "strings", "stringNumbers", "trainNumber", "headsign", "operator", "routeName", "vehicleRun",
                "quality", "dayPatterns", "dayPattern", "earlierHeadsigns", "legRouteNames", "firstStop", "station",
                "arrival", "departure", "access");
        assertThat(instanceFields(StationEdges.class)).containsExactlyInAnyOrder("edges", "slots", "size");
    }

    private static List<String> instanceFields(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields()).filter(field -> !Modifier.isStatic(field.getModifiers()))
                .map(Field::getName).toList();
    }

    /** Loads the app's classes anew, so that it sees which classes and resources are used. */
    private static class RecordingLoader extends ClassLoader {

        private final Set<String> classes = ConcurrentHashMap.newKeySet();
        private final Set<String> resources = ConcurrentHashMap.newKeySet();

        RecordingLoader() {
            super(FeedKeyTest.class.getClassLoader());
        }

        @Override
        public URL getResource(String name) {
            if (!name.endsWith(CLASS_SUFFIX)) resources.add(name);
            return super.getResource(name);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            if (!name.endsWith(CLASS_SUFFIX)) resources.add(name);
            InputStream in = super.getResourceAsStream(name);
            if (in == null || !name.endsWith(CLASS_SUFFIX)) return in;
            try (in) {
                return new ByteArrayInputStream(changed(name, in.readAllBytes()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** The class file as this loader gives it out. */
        byte[] changed(String file, byte[] bytes) {
            return bytes;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith(APP)) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> known = findLoadedClass(name);
                if (known != null) return known;
                String file = name.replace('.', '/') + CLASS_SUFFIX;
                classes.add(file);
                try (InputStream in = super.getResourceAsStream(file)) {
                    if (in == null) throw new ClassNotFoundException(name);
                    byte[] bytes = in.readAllBytes();
                    return defineClass(name, bytes, 0, bytes.length);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
    }
}
