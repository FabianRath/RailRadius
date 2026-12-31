package com.railradius.service;

import com.railradius.util.ContentVersion;
import com.railradius.util.PartFiles;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Makes the packed file of a region's {@link BrowserDataFile} (#486), and the updates that turn each of the last
 * versions a browser may have kept into it. It works on files alone, so that the data refresh can call it as the server
 * does: the region's unpacked file, the folder where the earlier versions are kept, and the folder for what it makes,
 * each file named {@code browser-data-<hash of its content>}. Which versions browsers have got is the caller's to say
 * ({@link #store}).
 */
@RequiredArgsConstructor
@Slf4j
final class PackedTimetables {

    static final String PACKED_SUFFIX = ".pack";
    static final String UPDATE_SUFFIX = ".update";
    // The version of the engine's models (MODELS_VERSION in engine/src/packed/mod.rs), which the head of a packed file
    // and of an update names beside the columns' format. A test holds it to the engine's
    static final int MODELS_VERSION = 2;
    private static final int HEAD_VERSION = BrowserDataFile.FORMAT_VERSION << 8 | MODELS_VERSION;
    private static final int MAGIC_BYTES = 4;
    // So a browser that missed up to three weekly refreshes still loads changes only
    private static final int KEPT_VERSIONS = 4;
    private static final String VERSION_SUFFIX = ".bin.gz";

    /** A made file: the hash of its content, where it is and its size. */
    record Packed(String version, Path file, long sizeBytes) {}

    /** An update from the region's version {@code from}. */
    record Update(String from, String version, Path file, long sizeBytes) {}

    record Made(Packed packed, List<Update> updates) {

        /** All files made. */
        Stream<Path> files() {
            return Stream.concat(Stream.of(packed.file()), updates.stream().map(Update::file));
        }
    }

    private final NativeEngine engine;
    private final Path versions;
    private final Path output;

    /**
     * Makes the files of the region's version, whose unpacked file is given and was built for today (an epoch day). An
     * update that can't be made, as from a file of another format, or that isn't less than half the packed file, is
     * left out.
     */
    Made make(String region, String version, Path unpacked, int today) throws IOException {
        Files.createDirectories(versions);
        Files.createDirectories(output);
        Path part = Files.createTempFile(output, "browser-data-", PartFiles.SUFFIX);
        Path earlier = Files.createTempFile(output, "browser-data-", PartFiles.SUFFIX);
        try {
            engine.packSmall(unpacked, part);
            Packed packed = keep(part, output, PACKED_SUFFIX);
            List<Update> updates = new ArrayList<>();
            for (Path file : kept(region)) {
                String from = versionOf(region, file);
                if (from.equals(version)) continue;
                unzip(file, earlier);
                update(from, earlier, unpacked, today, packed).ifPresent(updates::add);
            }
            return new Made(packed, List.copyOf(updates));
        } finally {
            Files.deleteIfExists(part);
            Files.deleteIfExists(earlier);
        }
    }

    private Optional<Update> update(String from, Path earlier, Path unpacked, int today, Packed packed)
            throws IOException {
        Path part = Files.createTempFile(output, "browser-data-", PartFiles.SUFFIX);
        try {
            engine.update(earlier, unpacked, today, part);
            if (Files.size(part) > packed.sizeBytes() / 2) return Optional.empty();
            Packed made = keep(part, output, UPDATE_SUFFIX);
            return Optional.of(new Update(from, made.version(), made.file(), made.sizeBytes()));
        } catch (IllegalStateException e) {
            log.info("No update from version {}: {}", from, e.getMessage());
            return Optional.empty();
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** Whether the file of that suffix is one the engine of this build unpacks or applies. */
    static boolean isReadable(Path file, String suffix) throws IOException {
        String magic = suffix.equals(PACKED_SUFFIX) ? "RRPK" : "RRPU";
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(MAGIC_BYTES + Integer.BYTES);
            return head.length == MAGIC_BYTES + Integer.BYTES
                    && magic.equals(new String(head, 0, MAGIC_BYTES, StandardCharsets.US_ASCII))
                    && ByteBuffer.wrap(head, MAGIC_BYTES, Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).getInt()
                    == HEAD_VERSION;
        }
    }

    /** Moves the part file to the directory, named by its content. */
    static Packed keep(Path part, Path directory, String suffix) throws IOException {
        String version = ContentVersion.of(Files.readAllBytes(part));
        Path file = directory.resolve("browser-data-" + version + suffix);
        PartFiles.moveOver(part, file);
        return new Packed(version, file, Files.size(file));
    }

    /** The region's kept versions, the last served first. */
    private List<Path> kept(String region) throws IOException {
        try (Stream<Path> files = Files.list(versions)) {
            return files.filter(file -> versionOf(region, file) != null)
                    .sorted(Comparator.comparing(PackedTimetables::writtenAt).reversed())
                    .toList();
        }
    }

    /** The version of a region's kept file; null for any other file. */
    private static String versionOf(String region, Path file) {
        String name = file.getFileName().toString();
        if (!name.startsWith(region + "-") || !name.endsWith(VERSION_SUFFIX)) return null;
        String version = name.substring(region.length() + 1, name.length() - VERSION_SUFFIX.length());
        // Not of a region whose name begins with this one's
        return version.matches("[0-9a-f]+") ? version : null;
    }

    private static FileTime writtenAt(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }

    /**
     * Keeps the unpacked file of a version that browsers get, for the updates of later ones, or marks it as served now
     * if it is there, and drops the region's beyond {@value #KEPT_VERSIONS} that were served longest ago: after a
     * rollback the version served may be the one kept longest, and is the one browsers have from now on.
     */
    void store(String region, String version, Path unpacked) throws IOException {
        Files.createDirectories(versions);
        Path file = versions.resolve(region + "-" + version + VERSION_SUFFIX);
        if (Files.exists(file)) {
            Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
        } else {
            Path part = Files.createTempFile(versions, "browser-data-", PartFiles.SUFFIX);
            try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(part))) {
                Files.copy(unpacked, out);
            }
            PartFiles.moveOver(part, file);
        }
        for (Path old : kept(region).stream().skip(KEPT_VERSIONS).toList()) Files.deleteIfExists(old);
    }

    private static void unzip(Path file, Path to) throws IOException {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file));
             OutputStream out = Files.newOutputStream(to)) {
            in.transferTo(out);
        }
    }
}
