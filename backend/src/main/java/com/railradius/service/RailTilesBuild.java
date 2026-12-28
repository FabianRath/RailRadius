package com.railradius.service;

import com.railradius.util.Step;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.List;

/**
 * Builds the rail tiles from an OSM extract and the store, run by scripts/rail-tiles.sh, and does only what a change
 * asks for: the rail layer follows the extract, the layer of the lines without timetable (#247) the extract and the
 * store. Both are built by Planetiler ({@link PlanetilerLayer}), at the same time, and joined ({@link TileLayers}).
 */
@Slf4j
public final class RailTilesBuild {

    private static final Path RAIL_SCHEMA = Path.of("scripts/rail-tiles.yml");
    private static final Path UNTIMED_SCHEMA = Path.of("scripts/untimed-tiles.yml");
    // Enough for the world's untimed lines
    private static final String UNTIMED_HEAP = "3g";
    private static final String PART_SUFFIX = ".part";

    private RailTilesBuild() {
    }

    /**
     * Arguments: the store, the rail-only .osm.pbf extract, Planetiler's jar, the bounds (west,south,east,north),
     * the heap of the rail layer's run, the tile file and the line file to write. The layers are kept next to the
     * extract. Runs in the repo root.
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 7) {
            throw new IllegalArgumentException("Usage: RailTilesBuild <store> <extract> <planetiler.jar> <bounds> "
                    + "<heap> <rail-tiles.pmtiles> <untimed-lines.json>");
        }
        Path store = Path.of(args[0]), extract = Path.of(args[1]), planetiler = Path.of(args[2]);
        Path tiles = Path.of(args[5]), lineFile = Path.of(args[6]);
        String bounds = args[3], heap = args[4];
        // The extract too: what is kept next to it may be shared with another checkout, which writes other files
        try (var _ = BuildLock.hold(tiles); var _ = BuildLock.hold(extract)) {
            build(store, extract, planetiler, bounds, heap, tiles, lineFile);
        }
    }

    private static void build(Path store, Path extract, Path planetiler, String bounds, String heap, Path tiles,
                              Path lineFile) throws IOException {
        Path railLayer = extract.resolveSibling(extract.getFileName() + ".rail-layer.pmtiles");
        Path untimedLayer = extract.resolveSibling(extract.getFileName() + ".untimed-layer.pmtiles");
        Path track = extract.resolveSibling(extract.getFileName() + ".untimed-lines.geojson");

        Step<Void> rail = Step.start("rail-layer", () -> {
            new PlanetilerLayer(planetiler, RAIL_SCHEMA, "osm", extract, bounds, heap).build(railLayer);
            return null;
        });
        UntimedLinesExtract.write(store, extract, track, lineFile);
        new PlanetilerLayer(planetiler, UNTIMED_SCHEMA, "untimed", track, bounds, UNTIMED_HEAP).build(untimedLayer);
        rail.join();
        join(railLayer, untimedLayer, tiles, List.of(planetiler, RAIL_SCHEMA, UNTIMED_SCHEMA, store, track, extract));
    }

    static void join(Path railLayer, Path untimedLayer, Path tiles, List<Path> inputs) throws IOException {
        BuildStamp stamp = BuildStamp.of(RailTilesBuild.class).files(List.of(railLayer, untimedLayer));
        List<Path> files = List.of(tiles, BuildInfo.fileOf(tiles));
        if (stamp.isOf(files, LocalDate.now())) {
            log.info("Rail tiles in {} are up to date", tiles);
            return;
        }
        Path part = tiles.resolveSibling(tiles.getFileName() + PART_SUFFIX);
        TileLayers.join(railLayer, untimedLayer, part);
        // Moved over the served file at the end, so the backend never serves half a tileset
        Files.move(part, tiles, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        // After the move, so build info never describes a file that is not in place (#156)
        BuildInfo.write(tiles, JsonFiles.contentHash(tiles), inputs);
        stamp.write(files, LocalDate.MAX);
        log.info("Rail tiles in {}: {} MB", tiles, Files.size(tiles) >> 20);
    }
}
