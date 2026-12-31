package com.railradius.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Optional;

/**
 * One PMTiles file that tiles are served from: a file on disk, or one that lies in the jar. A file on disk is opened
 * per request and never kept open, so a new one can be moved over it (on Windows too) and is served without a restart;
 * its index is read again when its header changed.
 */
@Slf4j
final class TileFile {

    private final String name;
    private final Opener opener;
    // The file read last. A rebuild changes the header: it holds the lengths of the tile data and directories and the
    // tile counts
    private volatile Version lastRead;
    // The header of a file that could not be read, so it is warned about once, not on every tile request
    private volatile byte[] unreadableHeader;

    private TileFile(String name, Opener opener) {
        this.name = name;
        this.opener = opener;
    }

    static TileFile on(Path file) {
        if (Files.isRegularFile(file)) BuildInfo.logUnchecked(file);
        return new TileFile(file.toString(), () -> Files.isRegularFile(file)
                ? Optional.of(PmTiles.Source.of(FileChannel.open(file, StandardOpenOption.READ)))
                : Optional.empty());
    }

    /** A file of the classpath, held in memory from the first time it is asked for. */
    static TileFile in(Resource resource) {
        Lazy bytes = new Lazy(resource);
        return new TileFile(resource.getDescription(),
                () -> resource.exists() ? Optional.of(PmTiles.Source.of(bytes.get())) : Optional.empty());
    }

    /** What {@code read} makes of the file; empty while there is none, or it is unreadable. */
    <T> Optional<T> read(Read<T> read) {
        try {
            Optional<PmTiles.Source> opened = opener.open();
            if (opened.isEmpty()) return Optional.empty();
            try (PmTiles.Source source = opened.get()) {
                Optional<Version> current = current(source);
                return current.isEmpty() ? Optional.empty() : read.apply(current.get(), source);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read the tiles {}", name, e);
            return Optional.empty();
        }
    }

    private Optional<Version> current(PmTiles.Source source) throws IOException {
        byte[] header = PmTiles.readHeader(source);
        Version known = lastRead;
        if (known != null && Arrays.equals(known.index().header(), header)) return Optional.of(known);
        return reread(source, header);
    }

    // One at a time: the many requests of the visitors after a new file must not each read all its directories
    private synchronized Optional<Version> reread(PmTiles.Source source, byte[] header) throws IOException {
        Version known = lastRead;
        if (known != null && Arrays.equals(known.index().header(), header)) return Optional.of(known);
        if (Arrays.equals(unreadableHeader, header)) return Optional.empty();
        try {
            PmTiles index = PmTiles.read(source);
            Version read = new Version(index, index.version(source));
            log.info("Tiles {}: z{}-z{}, {} tile entries, version {}", name, index.minZoom(), index.maxZoom(),
                    index.entryCount(), read.name());
            lastRead = read;
            return Optional.of(read);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read the tiles {}", name, e);
            unreadableHeader = header;
            return Optional.empty();
        }
    }

    record Version(PmTiles index, String name) {
    }

    interface Read<T> {
        Optional<T> apply(Version version, PmTiles.Source source) throws IOException;
    }

    private interface Opener {
        Optional<PmTiles.Source> open() throws IOException;
    }

    private static final class Lazy {

        private final Resource resource;
        private byte[] bytes;

        private Lazy(Resource resource) {
            this.resource = resource;
        }

        private synchronized byte[] get() {
            if (bytes == null) {
                try (InputStream in = resource.getInputStream()) {
                    bytes = in.readAllBytes();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return bytes;
        }
    }
}
