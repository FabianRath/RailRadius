package com.railradius.controller;

import com.railradius.dto.RailTileJson;
import com.railradius.service.RailTileStore;
import com.railradius.service.RailTileStore.RailTile;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The rail-only basemap tiles (#93), outside /api: static map data, not part of the public API.
 */
@RestController
@RequestMapping(RailTileStore.TILE_PATH)
@RequiredArgsConstructor
public class RailTileController {

    private static final MediaType VECTOR_TILE = MediaType.parseMediaType("application/vnd.mapbox-vector-tile");
    private static final String GZIP = "gzip";

    private final RailTileStore railTileStore;

    /**
     * 204 while no tiles are built: the map then keeps OpenFreeMap's rail layers. Not 404, which the browser would log
     * as an error on every page load of a server without tiles.
     */
    // Asked for anew on each visit, as it names the version that the tiles are kept under
    @GetMapping("tiles.json")
    public ResponseEntity<RailTileJson> tileJson() {
        return railTileStore.tileJson()
                .map(tileJson -> ResponseEntity.ok().cacheControl(CacheControl.noCache()).body(tileJson))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    /**
     * A page that was open while the file was replaced asks for its version still: it gets the new file's tile, not to
     * be kept.
     */
    @GetMapping("{version}/{zoom}/{x}/{y}.pbf")
    public ResponseEntity<byte[]> tile(@PathVariable String version, @PathVariable int zoom, @PathVariable int x,
                                       @PathVariable int y) {
        return railTileStore.tile(version, zoom, x, y)
                .map(tile -> answer(tile, tile.isCurrent() ? VersionedFileResponse.A_YEAR : CacheControl.noStore()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** The address from before #476, for pages opened before the release that brought it; to go one release later. */
    @GetMapping("{zoom}/{x}/{y}.pbf")
    public ResponseEntity<byte[]> unversionedTile(@PathVariable int zoom, @PathVariable int x, @PathVariable int y) {
        return railTileStore.tile("", zoom, x, y)
                .map(tile -> answer(tile, CacheControl.empty()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 204 for a tile without track inside a built tileset, which MapLibre draws as empty without an error. The gzipped
     * tile goes out as stored, with Content-Encoding: gzip, which every browser accepts.
     */
    private static ResponseEntity<byte[]> answer(RailTile tile, CacheControl caching) {
        if (tile.gzipped().isEmpty()) return ResponseEntity.noContent().cacheControl(caching).build();
        return ResponseEntity.ok().cacheControl(caching).contentType(VECTOR_TILE)
                .header(HttpHeaders.CONTENT_ENCODING, GZIP).body(tile.gzipped().get());
    }
}
