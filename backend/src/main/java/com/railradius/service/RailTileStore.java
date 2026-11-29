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
    private static final String TILE_TEMPLATE = TILE_PATH + "{z}/{x}/{y}.pbf";
    private static final String TILEJSON_VERSION = "3.0.0";

    private final Path file;
    // The index of the file whose header was read last. A rebuild changes the header: it holds the lengths of the
    // tile data and directories and the tile counts
    private volatile PmTiles archive;
    // The header of a file that could not be read, so it is warned about once, not on every tile request
    private volatile byte[] unreadableHeader;

    public RailTileStore(@Value("${railradius.rail-tiles.file:data/rail-tiles.pmtiles}") String file) {
        this.file = Path.of(file);
        if (Files.isRegularFile(this.file)) BuildInfo.log(this.file, BuildInfo.fileOf(this.file));
    }

    /** A tile's bytes as the file stores them. */
    public record RailTile(byte[] bytes, boolean gzipped) {
    }

    /** Empty while no tiles are built, or the file is unreadable. */
    public Optional<RailTileJson> tileJson() {
        return withArchive((archive, channel) -> Optional.of(new RailTileJson(TILEJSON_VERSION,
                List.of(TILE_TEMPLATE), archive.minZoom(), archive.maxZoom(), archive.boundsDeg())));
    }

    public boolean isBuilt() {
        return withArchive((archive, channel) -> Optional.of(archive)).isPresent();
    }

    /** Empty where the tile has no track, as Planetiler writes no empty tiles, or no tiles are built. */
    public Optional<RailTile> tile(int zoom, int x, int y) {
        return withArchive((archive, channel) -> archive.tile(channel, zoom, x, y)
                .map(bytes -> new RailTile(bytes, archive.tileGzipped())));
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
                    read.entries().size());
            archive = read;
            return Optional.of(read);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read the rail tiles {}", file, e);
            unreadableHeader = header;
            return Optional.empty();
        }
    }
}
