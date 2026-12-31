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
    // The index of the file whose header was read last. A rebuild changes the header: it holds the lengths of the
    // tile data and directories and the tile counts
    private volatile PmTiles archive;
    // The header of a file that could not be read, so it is warned about once, not on every tile request
    private volatile byte[] unreadableHeader;

    public RailTileStore(@Value("${railradius.rail-tiles.file:data/rail-tiles.pmtiles}") String file) {
        this.file = Path.of(file);
        if (Files.isRegularFile(this.file)) BuildInfo.logUnchecked(this.file);
    }

    /** With the file's version in the tiles' address; empty while no tiles are built, or the file is unreadable. */
    public Optional<RailTileJson> tileJson() {
        return withArchive((archive, channel) -> Optional.of(new RailTileJson(TILEJSON_VERSION,
                List.of(TILE_PATH + version(archive) + TILE_TEMPLATE), archive.minZoom(), archive.maxZoom(),
                archive.boundsDeg())));
    }

    /**
     * The tile as the file stores it, and whether {@code version} is this file's, both from the same file: a rebuild
     * moved over it in between can't give one version the other's tile. Empty while no tiles are built.
     */
    public Optional<RailTile> tile(String version, int zoom, int x, int y) {
        return withArchive((archive, channel) -> Optional.of(
                new RailTile(archive.tile(channel, zoom, x, y), version.equals(version(archive)))));
    }

    /**
     * @param gzipped   empty where the tile has no track, as Planetiler writes no empty tiles
     * @param isCurrent whether the version asked for is the file's
     */
    public record RailTile(Optional<byte[]> gzipped, boolean isCurrent) {
    }

    // Browsers keep a tile under it for a year. The header holds every section's length and the tile counts, and the
    // entries each tile's length, so another build gets another version
    private static String version(PmTiles archive) {
        return Integer.toHexString(Objects.hash(Arrays.hashCode(archive.header()), Arrays.hashCode(archive.lengths())));
    }

    private interface ArchiveRead<T> {
        Optional<T> apply(PmTiles archive, FileChannel channel) throws IOException;
    }

    private <T> Optional<T> withArchive(ArchiveRead<T> read) {
        if (!Files.isRegularFile(file)) return Optional.empty();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            Optional<PmTiles> current = current(channel);
            return current.isEmpty() ? Optional.empty() : read.apply(current.get(), channel);
        } catch (IOException e) {
            log.warn("Could not read the rail tiles {}", file, e);
            return Optional.empty();
        }
    }

    private Optional<PmTiles> current(FileChannel channel) throws IOException {
        byte[] header = PmTiles.readHeader(channel);
        PmTiles cached = archive;
        if (cached != null && Arrays.equals(cached.header(), header)) return Optional.of(cached);
        if (Arrays.equals(unreadableHeader, header)) return Optional.empty();
        try {
            PmTiles read = PmTiles.read(channel);
            log.info("Rail tiles {}: z{}-z{}, {} tile entries", file, read.minZoom(), read.maxZoom(),
                    read.entryCount());
            archive = read;
            return Optional.of(read);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read the rail tiles {}", file, e);
            unreadableHeader = header;
            return Optional.empty();
        }
    }
}
