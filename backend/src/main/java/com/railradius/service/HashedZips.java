package com.railradius.service;

import com.railradius.util.ContentVersion;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * The hash a store names its zips by ({@link ContentVersion#sha256}) with the name, size and time of each zip, so that
 * the weekly run needs not read all of them (4.4 GB) to see whether they are the served store's. A zip replaced by one
 * of the same size and time goes unnoticed.
 */
@Slf4j
record HashedZips(String hash, List<Zip> zips) {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HashedZips NONE = new HashedZips("", List.of());

    record Zip(String name, long bytes, Instant modified) {}

    /** Remembers in {@code file} that the zips, which are as {@link #list} found them, have this hash. */
    static void remember(Path file, String hash, List<Zip> zips) {
        try {
            JsonFiles.write(JSON.writerWithDefaultPrettyPrinter(), new HashedZips(hash, zips), file);
        } catch (IOException e) {
            // Only saves reading them: not worth a failed run
            log.warn("Hash of the zips not kept, the next run reads them again", e);
        }
    }

    static List<Zip> list(List<Path> files) throws IOException {
        List<Zip> zips = new ArrayList<>();
        for (Path file : files) {
            zips.add(new Zip(file.getFileName().toString(), Files.size(file),
                    Files.getLastModifiedTime(file).toInstant()));
        }
        return zips;
    }

    /** Whether {@code served} was built from these zips; reads them only if what {@code file} remembers can't tell. */
    static boolean areOf(BuildInfo served, List<Path> files, Path file) throws IOException {
        HashedZips remembered = read(file);
        List<Zip> now = list(files);
        boolean isServedHash = remembered.hash.equalsIgnoreCase(served.sourceHash());
        if (remembered.zips.equals(now)) return isServedHash;
        // The hash is over all bytes in a row: with another number of them it is another one
        if (isServedHash && bytes(remembered.zips) != bytes(now)) return false;
        byte[] hash = ContentVersion.sha256(files);
        remember(file, HexFormat.of().formatHex(hash), now);
        return served.isOf(hash);
    }

    private static HashedZips read(Path file) {
        if (!Files.exists(file)) return NONE;
        try {
            return JsonFiles.read(JSON, file, HashedZips.class);
        } catch (IOException e) {
            JsonFiles.moveAside(file, e);
            return NONE;
        }
    }

    private static long bytes(List<Zip> zips) {
        return zips.stream().mapToLong(Zip::bytes).sum();
    }
}
