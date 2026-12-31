package com.railradius.controller;

import com.railradius.dto.TileJson;
import com.railradius.service.TileStore;
import com.railradius.service.TileStore.Tile;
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
 * The map tiles of {@link TileStore}, {@code rail} (#93) and {@code base} (#482), outside /api: static map data, not
 * part of the public API.
 */
@RestController
@RequestMapping(TileStore.PATH)
@RequiredArgsConstructor
public class TileController {

    private static final MediaType VECTOR_TILE = MediaType.parseMediaType("application/vnd.mapbox-vector-tile");

    private final TileStore tileStore;

    /**
     * 204 while the set has no file: the map then keeps OpenFreeMap's rail layers. Not 404, which the browser would log
     * as an error on every page load of a server without tiles.
     */
    // Asked for anew on each visit, as it names the version that the tiles are kept under
    @GetMapping("{set}/tiles.json")
    public ResponseEntity<TileJson> tileJson(@PathVariable String set) {
        return tileStore.tileJson(set)
                .map(tileJson -> ResponseEntity.ok().cacheControl(CacheControl.noCache()).body(tileJson))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    /**
     * A page that was open while the file was replaced asks for its version still: it gets the new file's tile, not to
     * be kept.
     */
    @GetMapping("{set}/{version}/{zoom}/{x}/{y}.pbf")
    public ResponseEntity<byte[]> tile(@PathVariable String set, @PathVariable String version,
                                       @PathVariable int zoom, @PathVariable int x, @PathVariable int y) {
        return tileStore.tile(set, version, zoom, x, y)
                .map(tile -> answer(tile, tile.isCurrent() ? VersionedFileResponse.A_YEAR : CacheControl.noStore()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * The rail tiles' address from before #476, for pages opened before the release that brought it; to go one release
     * later.
     */
    @GetMapping("rail/{zoom}/{x}/{y}.pbf")
    public ResponseEntity<byte[]> unversionedRailTile(@PathVariable int zoom, @PathVariable int x,
                                                      @PathVariable int y) {
        return tileStore.tile("rail", "", zoom, x, y)
                .map(tile -> answer(tile, CacheControl.empty()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 204 for a tile the file has nothing for, which MapLibre draws as empty without an error. A tile goes out as
     * stored, whatever the request's Accept-Encoding says: the server has no decoder for Brotli, and every browser
     * that can run the map takes both over HTTPS.
     */
    private static ResponseEntity<byte[]> answer(Tile tile, CacheControl caching) {
        if (tile.stored().isEmpty()) return ResponseEntity.noContent().cacheControl(caching).build();
        return ResponseEntity.ok().cacheControl(caching).contentType(VECTOR_TILE)
                .header(HttpHeaders.CONTENT_ENCODING, tile.encoding()).body(tile.stored().get());
    }
}
