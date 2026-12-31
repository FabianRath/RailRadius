package com.railradius.service;

import com.railradius.util.BestGzipOutputStream;
import com.railradius.util.ContentVersion;
import com.railradius.util.PartFiles;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Set;

/**
 * Gzipped files named by their content, which a browser can cache for good: the browser data (#9) and the landscape
 * (#464). Each is {@code <prefix><version><suffix>.gz}, its version a hash of the gzipped file.
 */
@Slf4j
final class VersionedGzipFiles {

    private static final String GZIP_SUFFIX = ".gz";

    record VersionedFile(String version, Path file, long sizeBytes) {}

    /** Writes a file's content, before gzip. */
    interface Content {
        void writeTo(OutputStream out) throws IOException;
    }

    private VersionedGzipFiles() {
    }

    static VersionedFile write(Path directory, String prefix, String suffix, Content content) throws IOException {
        Path part = Files.createTempFile(directory, prefix, suffix + GZIP_SUFFIX + PartFiles.SUFFIX);
        try {
            MessageDigest digest = ContentVersion.digest();
            try (OutputStream out = new BestGzipOutputStream(
                    new DigestOutputStream(Files.newOutputStream(part), digest))) {
                content.writeTo(out);
            }
            String version = ContentVersion.of(digest);
            Path file = directory.resolve(prefix + version + suffix + GZIP_SUFFIX);
            PartFiles.moveOver(part, file);
            return new VersionedFile(version, file, Files.size(file));
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** Deletes the files of the directory that match the glob, but not those to keep. */
    static void delete(Path directory, String glob, Set<Path> keep) {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, glob)) {
            for (Path file : files) {
                if (keep.contains(file)) continue;
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    log.debug("Could not delete {} yet", file, e);
                }
            }
        } catch (IOException e) {
            log.warn("Could not delete old files in {}", directory, e);
        }
    }
}
