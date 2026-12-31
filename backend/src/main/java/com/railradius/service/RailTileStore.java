package com.railradius.service;

import com.railradius.dto.RailTileJson;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The rail-only basemap tiles (#93) that scripts/rail-tiles.sh builds, one PMTiles file (#173). The file is opened per
 * request and never kept open, so a rebuild can be moved over it (on Windows too) and is served without a restart;
 * its index is read again when its header changed.
 */
@Service
@Slf4j
public class RailTileStore {

    public static final String TILE_PATH = "/tiles/rail/";
    private static final String TILE_TEMPLATE = "/{z}/{x}/{y}.pbf";
    private static final String TILEJSON_VERSION = "3.0.0";

    private final Path file;
    // The file whose header was read last. A rebuild changes the header: it holds the lengths of the tile data and
    // directories and the tile counts
    private volatile ReadFile lastRead;
    // The header of a file that could not be read, so it is warned about once, not on every tile request
    private volatile byte[] unreadableHeader;

    public RailTileStore(@Value("${railradius.rail-tiles.file:data/rail-tiles.pmtiles}") String file) {
        this.file = Path.of(file);
        if (Files.isRegularFile(this.file)) BuildInfo.logUnchecked(this.file);
    }

    /** With the file's version in the tiles' address; empty while no tiles are built, or the file is unreadable. */
    public Optional<RailTileJson> tileJson() {
        return withFile((read, channel) -> Optional.of(new RailTileJson(TILEJSON_VERSION,
                List.of(TILE_PATH + read.version() + TILE_TEMPLATE), read.index().minZoom(), read.index().maxZoom(),
                read.index().boundsDeg())));
    }

    /**
     * The tile as the file stores it, and whether {@code version} is this file's, both from the same file: a rebuild
     * moved over it in between can't give one version the other's tile. Empty while no tiles are built.
     */
    public Optional<RailTile> tile(String version, int zoom, int x, int y) {
        return withFile((read, channel) -> Optional.of(
                new RailTile(read.index().tile(channel, zoom, x, y), version.equals(read.version()))));
    }

    /**
     * @param gzipped   empty where the tile has no track, as Planetiler writes no empty tiles
     * @param isCurrent whether the version asked for is the file's
     */
    public record RailTile(Optional<byte[]> gzipped, boolean isCurrent) {
    }

    private record ReadFile(PmTiles index, String version) {

        // Browsers keep a tile under its version for a year. The header holds every section's length and the tile
        // counts, and the entries each tile's length, so another build gets another version
        ReadFile(PmTiles index) {
            this(index, Integer.toHexString(
                    Objects.hash(Arrays.hashCode(index.header()), Arrays.hashCode(index.lengths()))));
        }
    }

    private interface FileRead<T> {
        Optional<T> apply(ReadFile read, FileChannel channel) throws IOException;
    }

    private <T> Optional<T> withFile(FileRead<T> read) {
        if (!Files.isRegularFile(file)) return Optional.empty();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            Optional<ReadFile> current = current(channel);
            return current.isEmpty() ? Optional.empty() : read.apply(current.get(), channel);
        } catch (IOException e) {
            log.warn("Could not read the rail tiles {}", file, e);
            return Optional.empty();
        }
    }

    private Optional<ReadFile> current(FileChannel channel) throws IOException {
        byte[] header = PmTiles.readHeader(channel);
        ReadFile known = lastRead;
        if (known != null && Arrays.equals(known.index().header(), header)) return Optional.of(known);
        if (Arrays.equals(unreadableHeader, header)) return Optional.empty();
        try {
            PmTiles index = PmTiles.read(channel);
            log.info("Rail tiles {}: z{}-z{}, {} tile entries", file, index.minZoom(), index.maxZoom(),
                    index.entryCount());
            ReadFile read = new ReadFile(index);
            lastRead = read;
            return Optional.of(read);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read the rail tiles {}", file, e);
            unreadableHeader = header;
            return Optional.empty();
        }
    }
}
