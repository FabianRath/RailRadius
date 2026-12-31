package com.railradius.service;

import com.railradius.dto.TileJson;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The map tiles the server has itself, in two sets: the rail-only tiles (#93) that scripts/rail-tiles.sh builds, and
 * the base map (#482). A set is served from the first of its files that can be read: the base map's is the world to
 * zoom 14, and without it the small one in the jar, the world to zoom 5.
 */
@Service
public class TileStore {

    public static final String PATH = "/tiles/";
    private static final String TILE_TEMPLATE = "/{z}/{x}/{y}.pbf";
    private static final String TILEJSON_VERSION = "3.0.0";

    private final Map<String, List<TileFile>> sets;

    public TileStore(@Value("${railradius.rail-tiles.file:data/rail-tiles.pmtiles}") String railFile,
                     @Value("${railradius.base-tiles.file:data/base-tiles.pmtiles}") String baseFile,
                     @Value("classpath:map/base-tiles-small.pmtiles") Resource smallBaseFile) {
        this.sets = Map.of(
                "rail", List.of(TileFile.on(Path.of(railFile))),
                "base", List.of(TileFile.on(Path.of(baseFile)), TileFile.in(smallBaseFile)));
    }

    /** With the file's version in the tiles' address; empty while the set has no readable file. */
    public Optional<TileJson> tileJson(String set) {
        return read(set, (version, source) -> Optional.of(new TileJson(TILEJSON_VERSION,
                List.of(PATH + set + "/" + version.name() + TILE_TEMPLATE), version.index().minZoom(),
                version.index().maxZoom(), version.index().boundsDeg())));
    }

    /**
     * The tile as the file stores it, and whether {@code asked} is this file's version, both from the same file: a new
     * one moved over it in between can't give one version the other's tile. Empty without a readable file, and for a
     * tile outside the zooms and the grid the file covers.
     */
    public Optional<Tile> tile(String set, String asked, int zoom, int x, int y) {
        return read(set, (version, source) -> {
            PmTiles index = version.index();
            if (!index.covers(zoom, x, y)) return Optional.empty();
            return Optional.of(new Tile(index.tile(source, zoom, x, y), index.contentEncoding(),
                    asked.equals(version.name())));
        });
    }

    private <T> Optional<T> read(String set, TileFile.Read<T> read) {
        for (TileFile file : sets.getOrDefault(set, List.of())) {
            // Wrapped, so that a file that says "no such tile" is not taken for one that can't be read
            Optional<Optional<T>> answer = file.read((version, source) -> Optional.of(read.apply(version, source)));
            if (answer.isPresent()) return answer.get();
        }
        return Optional.empty();
    }

    /**
     * @param stored    the tile's bytes, compressed as {@code encoding} says; empty where the file has nothing to draw
     * @param isCurrent whether the version asked for is the file's
     */
    public record Tile(Optional<byte[]> stored, String encoding, boolean isCurrent) {
    }
}
