package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * A set of map tiles as TileJSON 3.0, returned by {@code GET /tiles/<set>/tiles.json} while the set has a file. Without
 * the rail tiles' the map keeps OpenFreeMap's own rail layers.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class TileJson {

    private String tilejson;
    // Path templates relative to the site, e.g. /tiles/rail/<version>/{z}/{x}/{y}.pbf
    private List<String> tiles;
    private int minzoom;
    private int maxzoom;
    // West, south, east, north in degrees: MapLibre requests no tile outside
    private List<Double> bounds;
}
