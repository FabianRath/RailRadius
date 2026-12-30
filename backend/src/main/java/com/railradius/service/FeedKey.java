package com.railradius.service;

import com.railradius.util.ContentVersion;
import com.railradius.util.ResourceLines;
import com.railradius.util.ResourceLines.HeadedLine;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Names a parsed feed by everything its parse depends on but the build day ({@link ParsedFeed.BuildDays}): the zip,
 * the source's rule lines, and the code with what it runs on, the cache's own included, so that a fix to the cache
 * throws away what was kept before it. Two feeds with one key are the same ({@link ParsedFeedCache}).
 */
final class FeedKey {

    // Each of their lines begins with the source it is for, or several with commas, and no other feed's parse reads it.
    // Any other resource of the code counts whole, for every feed
    static final Set<String> RULE_FILES = Set.of("feed-quality.txt", "not-rail.txt", "placeholder-trips.txt",
            "route-types.txt", "station-name-rules.txt", "station-overrides.txt", "through-places.txt",
            "train-categories.txt", "train-category-columns.txt", "train-name-rules.txt", "train-number-feeds.txt",
            "two-language-names.txt");
    // The parser, and what writes and reads its result: with all that they reach
    static final List<Class<?>> CODE_ROOTS = List.of(FeedReader.class, ParsedFeedFile.class);
    // The cache itself: these classes and their nested ones only, as they reach into half the backend
    static final List<Class<?>> CACHE_CLASSES =
            List.of(ParsedFeedCache.class, FeedKey.class, FeedWarnings.class, ParsedFeedFile.class);
    private static final Pattern SOURCE = Pattern.compile("[a-z0-9._-]+");

    private FeedKey() {
    }

    /**
     * What every feed is parsed with, as the files on disk have it.
     *
     * @param version the code of the parse and of the cache, the libraries, Java and the time zone data
     * @param rules   the lines of each of {@link #RULE_FILES}, each under its heading
     */
    record Code(String version, Map<String, List<HeadedLine>> rules) {

        static Code onDisk() {
            try {
                String version = String.join(" ", CodeVersion.of(CODE_ROOTS, RULE_FILES), cacheCode(),
                        System.getProperty("java.vm.vendor"), System.getProperty("os.arch"),
                        Locale.getDefault().toString(), Charset.defaultCharset().name(), BuildInfo.timeZonesHere());
                return new Code(version, RULE_FILES.stream().collect(Collectors.toMap(Function.identity(),
                        file -> ResourceLines.readUnderHeadings("/" + file))));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /**
         * Loads every class of the parse now: one first used later would be read from disk then, which may hold another
         * version of it by that time than the one the key names.
         */
        static void loadClasses() {
            try {
                for (String file : files()) {
                    if (!file.endsWith(".class")) continue;
                    String name = file.substring(0, file.length() - ".class".length()).replace('/', '.');
                    Class.forName(name, true, FeedKey.class.getClassLoader());
                }
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("A class the parse names is gone", e);
            }
        }

        /** Whether a class or resource of the parse, or the jar that holds it, was written after the given time. */
        static boolean changedSince(Instant time) {
            for (String file : files()) {
                try {
                    URL url = FeedKey.class.getClassLoader().getResource(file);
                    if (url == null) return true;
                    URLConnection connection = url.openConnection();
                    // Asking for the time opens the file, and until it is closed Windows lets nobody replace it
                    try (InputStream _ = connection.getInputStream()) {
                        if (connection.getLastModified() > time.toEpochMilli()) return true;
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return false;
        }

        private static String cacheCode() throws IOException {
            MessageDigest digest = ContentVersion.digest();
            for (String file : cacheFiles()) {
                try (InputStream in = FeedKey.class.getClassLoader().getResourceAsStream(file)) {
                    add(digest, file);
                    digest.update(in.readAllBytes());
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        }

        private static List<String> cacheFiles() {
            return CACHE_CLASSES.stream().flatMap(type -> Arrays.stream(type.getNestMembers()))
                    .map(type -> type.getName().replace('.', '/') + ".class").sorted().toList();
        }

        /** The classes and resources of the parse and of the cache. */
        private static Set<String> files() {
            Set<String> files = new TreeSet<>();
            try {
                for (Class<?> root : CODE_ROOTS) CodeVersion.collect(root, files, new TreeSet<>());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            files.addAll(cacheFiles());
            return files;
        }
    }

    static byte[] of(Code code, String source, byte[] zipHash) {
        MessageDigest digest = ContentVersion.digest();
        add(digest, code.version(), source);
        RULE_FILES.stream().sorted().forEach(file -> {
            add(digest, file);
            code.rules().getOrDefault(file, List.of()).stream()
                    .filter(line -> mayConcern(source, line.line()))
                    .forEach(line -> add(digest, line.heading(), line.line()));
        });
        digest.update(zipHash);
        return digest.digest();
    }

    /** A line that doesn't begin with sources counts for every feed. */
    private static boolean mayConcern(String source, String line) {
        List<String> sources = Arrays.stream(line.split(";", 2)[0].split(",", -1)).map(String::strip).toList();
        return sources.contains(source) || !sources.stream().allMatch(name -> SOURCE.matcher(name).matches());
    }

    /** Each part with its length before it, so that no two lists of parts give the same bytes. */
    private static void add(MessageDigest digest, Object... parts) {
        for (Object part : parts) {
            byte[] utf8 = String.valueOf(part).getBytes(StandardCharsets.UTF_8);
            digest.update((utf8.length + ":").getBytes(StandardCharsets.US_ASCII));
            digest.update(utf8);
        }
    }
}
