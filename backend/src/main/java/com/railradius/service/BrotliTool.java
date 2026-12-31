package com.railradius.service;

import com.railradius.util.PartFiles;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/**
 * Brotli by Ubuntu's {@code brotli} tool (#485), as Java has no encoder; scripts/provision.sh installs it. Where it is
 * missing, as on Windows, files go out gzipped only.
 */
@Slf4j
class BrotliTool {

    private static final String PLAIN_SUFFIX = ".plain";

    private final List<String> command;
    private final Duration timeout;

    BrotliTool(List<String> command, Duration timeout) {
        this.command = List.copyOf(command);
        this.timeout = timeout;
    }

    /**
     * Compresses what the gzipped file holds into {@code to}, which appears whole or not at all; without it the file
     * goes out gzipped. One at a time: each takes about 100 MB beside the heap and a processor for seconds.
     */
    synchronized void compress(Path gzipped, Path to) {
        Path plain = to.resolveSibling(to.getFileName() + PLAIN_SUFFIX + PartFiles.SUFFIX);
        Path part = to.resolveSibling(to.getFileName() + PartFiles.SUFFIX);
        try {
            try (InputStream in = new GZIPInputStream(Files.newInputStream(gzipped))) {
                Files.copy(in, plain, StandardCopyOption.REPLACE_EXISTING);
            }
            run(plain, part);
            PartFiles.moveOver(part, to);
        } catch (IOException e) {
            log.warn("No Brotli file {}: {}", to.getFileName(), e.getMessage());
        } finally {
            delete(plain);
            delete(part);
        }
    }

    private void run(Path from, Path to) throws IOException {
        List<String> arguments = new ArrayList<>(command);
        arguments.addAll(List.of("--quality=11", "--force", "--output=" + to, from.toString()));
        Process process = new ProcessBuilder(arguments)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IOException("brotli did not end within " + timeout.toSeconds() + " s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while brotli ran", e);
        } finally {
            process.destroyForcibly();
        }
        if (process.exitValue() != 0) throw new IOException("brotli ended with " + process.exitValue());
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("Could not delete {}", file, e);
        }
    }
}
