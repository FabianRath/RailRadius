import com.onthegomap.planetiler.FeatureCollector;
import com.onthegomap.planetiler.FeatureMerge;
import com.onthegomap.planetiler.Planetiler;
import com.onthegomap.planetiler.VectorTile;
import com.onthegomap.planetiler.config.Arguments;
import com.onthegomap.planetiler.config.PlanetilerConfig;
import com.onthegomap.planetiler.geo.GeometryException;
import com.onthegomap.planetiler.geo.TileCoord;
import com.onthegomap.planetiler.reader.SourceFeature;
import org.locationtech.jts.algorithm.Area;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.geom.TopologyException;
import org.locationtech.jts.geom.util.PolygonExtracter;
import org.locationtech.jts.operation.overlayng.UnaryUnionNG;
import org.openmaptiles.OpenMapTilesProfile;
import org.openmaptiles.generated.OpenMapTilesSchema;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The base map under RailRadius (#479): Planetiler's OpenMapTiles profile, cut down to what the pages draw. The
 * geometry is the profile's own, but for the joining of water; here features that no page shows are left out, and each
 * kept one is filed in a layer that says what its attributes said, as the pages draw layers without filters (#482,
 * #483). The names of the layers and of a label's attributes are a contract with the page:
 * docs/architecture/data-pipeline.md. Run from source by scripts/base-tiles.sh, with Planetiler's jar on the class path.
 */
public final class BaseMapTiles extends OpenMapTilesProfile {

    private static final int LAST_COUNTRY_ZOOM = 7, LAST_MAJOR_COUNTRY_ZOOM = 5, LAST_ICE_ZOOM = 7;
    private static final int LAST_CITY_ZOOM = 13, LAST_LARGE_CITY_ZOOM = 11, FIRST_CLAIMED_BORDER_ZOOM = 5;
    private static final int FIRST_OSM_SEA_ZOOM = 6;
    private static final int LARGE_CITY_RANK = 3, MAJOR_COUNTRY_RANK = 1;
    private static final int NO_SIMPLIFICATION = -1;
    // A tile's grid: 4096 steps on its 256
    private static final PrecisionModel TILE_GRID = new PrecisionModel(16);
    private static final GeometryFactory SHAPES = new GeometryFactory();
    // Of a tile's 256. Lines are at most 3 px wide with their blur up to z7, on closer levels up to 9
    private static final double AREA_BUFFER_PX = 0.5, FAR_LINE_BUFFER_PX = 1.5, NEAR_LINE_BUFFER_PX = 4;
    private static final int LAST_FAR_ZOOM = 7;
    private static final Envelope AREA_BOX =
            new Envelope(-AREA_BUFFER_PX, 256 + AREA_BUFFER_PX, -AREA_BUFFER_PX, 256 + AREA_BUFFER_PX);
    private static final EdgeCut AREA_CUT = new EdgeCut(-AREA_BUFFER_PX, 256 + AREA_BUFFER_PX);
    // The sea and the lakes lie flat in the landscape; rivers and ponds follow its terrain (lib/water-tiles.mjs)
    private static final Set<String> FLAT_WATER = Set.of("ocean", "lake");
    private static final List<String> WATER_LAYERS = List.of("water", "river_pond");
    private static final List<String> AREA_LAYERS = List.of("water", "river_pond", "glacier", "ice_shelf");
    private static final List<String> BORDER_LAYERS = List.of("country", "country_sea");
    private static final Set<String> RANKED_PLACES = Set.of("town", "village");
    // Where a place carries its names of PlaceNames until its label is made, beside the profile's own name:<language>
    private static final String LABEL_PREFIX = "label:";

    private final PlanetilerConfig config;
    private final PlaceNames names;

    private BaseMapTiles(Planetiler runner, PlaceNames names) {
        super(runner);
        config = runner.config();
        this.names = names;
    }

    public static void main(String[] args) throws Exception {
        Arguments arguments = Arguments.fromArgsOrConfigFile(args);
        Path sources = arguments.file("sources", "folder of the downloaded sources", Path.of("data"));
        Path osm = arguments.file("osm", "the OSM extract to draw", Path.of("planet.base.osm.pbf"));
        PlaceNames names = new PlaceNames(arguments.file("names", "what the station names are made from",
                Path.of("station-names.json")));
        Path output = arguments.file("out", "the tile file to write", Path.of("base.pmtiles"));
        Planetiler planetiler = Planetiler.create(arguments)
                .setDefaultLanguages(OpenMapTilesSchema.LANGUAGES)
                .setProfile(runner -> new BaseMapTiles(runner, names));
        // The sea comes from Natural Earth up to z5
        if (planetiler.config().maxzoom() >= FIRST_OSM_SEA_ZOOM) {
            planetiler.addShapefileSource("EPSG:3857", WATER_POLYGON_SOURCE,
                    sources.resolve("water-polygons-split-3857.zip"));
        }
        planetiler.addNaturalEarthSource(NATURAL_EARTH_SOURCE, sources.resolve("natural_earth_vector.sqlite.zip"))
                .addOsmSource(OSM_SOURCE, osm)
                .setOutput(output)
                .run();
    }

    @Override
    public void processFeature(SourceFeature source, FeatureCollector features) {
        // Nearly all nodes only shape ways; asking every layer about each took half the build's time
        if (source.isPoint() && source.tags().isEmpty()) return;
        super.processFeature(source, features);
        // Copied: leaving one out takes it from the collector's list
        List<FeatureCollector.Feature> found = new ArrayList<>();
        features.forEach(found::add);
        for (FeatureCollector.Feature feature : found) {
            limitZooms(feature);
            if (feature.getLayer().equals("place")) putNames(feature, source);
        }
    }

    private void putNames(FeatureCollector.Feature place, SourceFeature source) {
        Object country = place.getAttrsAtZoom(place.getMaxZoom()).get("iso_a2");
        for (String language : names.languages()) {
            if (country instanceof String code) {
                place.setAttr(LABEL_PREFIX + language, PlaceNames.country(code, language));
                continue;
            }
            try {
                Coordinate point = source.latLonGeometry().getCoordinate();
                place.setAttr(LABEL_PREFIX + language,
                        names.place(source.tags(), point.getY(), point.getX(), language).orElse(null));
            } catch (GeometryException e) {
                throw new IllegalStateException("A place without a point: " + source, e);
            }
        }
    }

    /** Leaves out early what no zoom level draws, so that it never reaches the disk. */
    private static void limitZooms(FeatureCollector.Feature feature) {
        Map<String, Object> tags = feature.getAttrsAtZoom(feature.getMaxZoom());
        switch (feature.getLayer()) {
            case "landcover" -> {
                if (iceLayer(tags) == null) feature.omit();
                else feature.setMaxZoom(Math.min(feature.getMaxZoom(), LAST_ICE_ZOOM));
            }
            case "boundary" -> {
                if (borderLayer(tags) == null) feature.omit();
            }
            case "place" -> {
                Object kind = tags.get("class");
                if ("country".equals(kind)) feature.setMaxZoom(LAST_COUNTRY_ZOOM);
                // A town with a rank takes a place in the grid that limits the cities without one
                else if ("city".equals(kind) || RANKED_PLACES.contains(kind) && tags.get("rank") != null) {
                    feature.setMaxZoom(LAST_CITY_ZOOM);
                } else {
                    feature.omit();
                }
            }
            default -> { }
        }
    }

    private static String iceLayer(Map<String, Object> tags) {
        return tags.get("subclass") instanceof String kind && (kind.equals("glacier") || kind.equals("ice_shelf"))
                ? kind : null;
    }

    private static String borderLayer(Map<String, Object> tags) {
        if (!(tags.get("admin_level") instanceof Number level)) return null;
        return level.intValue() == 2 ? "country" : level.intValue() == 4 ? "state" : null;
    }

    @Override
    public Map<String, List<VectorTile.Feature>> postProcessTileFeatures(
            TileCoord tile, Map<String, List<VectorTile.Feature>> layers)
            throws GeometryException {
        Map<String, List<VectorTile.Feature>> drawn = new HashMap<>();
        for (var layer : layers.entrySet()) {
            // Planetiler asks for the whole tile before the single layers, but the profile's own joining comes first
            List<VectorTile.Feature> features = layer.getKey().equals("water")
                    ? joinedByKind(layer.getValue(), config.minFeatureSize(tile.z()))
                    : super.postProcessLayerFeatures(layer.getKey(), tile.z(), layer.getValue());
            for (VectorTile.Feature feature : features) {
                if (feature == null) continue;
                String name = drawnLayer(feature, tile.z());
                // A label is drawn by the tile its point lies in; the copies in the tiles around are only dropped there.
                // At z0 a place has three points, two of them in the copies of the world to the left and right
                VectorTile.VectorGeometry shape = feature.layer().equals("place")
                        ? feature.geometry().filterPointsOutsideBuffer(0) : feature.geometry();
                if (name == null || shape.isEmpty()) continue;
                drawn.computeIfAbsent(name, n -> new ArrayList<>())
                        .add(new VectorTile.Feature(name, VectorTile.NO_FEATURE_ID, shape, label(feature)));
            }
        }
        // Without their tags, water areas that touch and river pieces that meet are one
        for (String water : WATER_LAYERS) {
            drawn.computeIfPresent(water, (n, areas) -> areas.size() < 2 ? areas : joined(areas, 0));
        }
        for (String areas : AREA_LAYERS) {
            drawn.computeIfPresent(areas, (n, features) -> features.stream().map(BaseMapTiles::narrowEdge)
                    .filter(Objects::nonNull).toList());
        }
        double edge = tile.z() <= LAST_FAR_ZOOM ? FAR_LINE_BUFFER_PX : NEAR_LINE_BUFFER_PX;
        drawn.computeIfPresent("waterway", (n, lines) -> FeatureMerge.mergeLineStrings(
                lines, 0, NO_SIMPLIFICATION, AREA_BUFFER_PX * 2));
        // State borders stay as they are: they are dashed, and joining them would move the dashes against today's
        for (String borders : BORDER_LAYERS) {
            drawn.computeIfPresent(borders, (n, lines) -> FeatureMerge.mergeLineStrings(
                    lines, 0, NO_SIMPLIFICATION, edge));
        }
        return drawn;
    }

    /** Done above, before the features moved into the page's layers. */
    @Override
    public List<VectorTile.Feature> postProcessLayerFeatures(String layer, int zoom, List<VectorTile.Feature> items) {
        return items;
    }

    /**
     * A fill without an outline needs next to nothing beyond its tile's edge; the profile gives it 4 px of 256. Cut
     * last (null when nothing is left): cut at the source, a lake that reaches over the edge would count as smaller
     * and could be left out.
     */
    private static VectorTile.Feature narrowEdge(VectorTile.Feature area) {
        try {
            Geometry shape = area.geometry().decode();
            if (AREA_BOX.contains(shape.getEnvelopeInternal())) return area;
            Geometry cut = AREA_CUT.cut(shape);
            return cut == null ? null : area.copyWithNewGeometry(cut);
        } catch (GeometryException e) {
            return area;
        }
    }

    /** The profile's joining of water, which also leaves out what is too small, through joined() for the reason there. */
    private static List<VectorTile.Feature> joinedByKind(List<VectorTile.Feature> water, double minArea) {
        if (water.size() < 2) return water;
        return water.stream()
                .collect(Collectors.groupingBy(VectorTile.Feature::tags, LinkedHashMap::new, Collectors.toList()))
                .values().stream().flatMap(alike -> joined(alike, minArea).stream()).toList();
    }

    /**
     * One area of all that overlap or touch, without the parts whose outer ring is no larger than minArea. Not by
     * Planetiler's FeatureMerge: its buffer(0) fills some holes of perfectly valid polygons, which drowned islands.
     */
    private static List<VectorTile.Feature> joined(List<VectorTile.Feature> areas, double minArea) {
        try {
            List<Geometry> shapes = new ArrayList<>(areas.size());
            for (VectorTile.Feature area : areas) shapes.add(area.geometry().decode());
            Geometry union = UnaryUnionNG.union(SHAPES.buildGeometry(shapes), TILE_GRID);
            List<Polygon> kept = new ArrayList<>();
            for (Object part : PolygonExtracter.getPolygons(union)) {
                Polygon polygon = (Polygon) part;
                if (Area.ofRing(polygon.getExteriorRing().getCoordinateSequence()) > minArea) kept.add(polygon);
            }
            if (kept.isEmpty()) return List.of();
            // A tile's outer rings run against JTS's normal form. Normalized first, as the union hands a part that
            // meets no other back as it came
            return List.of(areas.getFirst().copyWithNewGeometry(SHAPES.buildGeometry(kept).norm().reverse()));
        } catch (GeometryException | TopologyException e) {
            return areas;
        }
    }

    /** The layer a feature is drawn in on this zoom level, null when it is not drawn. */
    private static String drawnLayer(VectorTile.Feature feature, int zoom) {
        Map<String, Object> tags = feature.tags();
        return switch (feature.layer()) {
            case "water" -> waterLayer(tags);
            case "waterway" -> "waterway";
            case "landcover" -> iceLayer(tags);
            case "boundary" -> drawnBorder(tags, zoom);
            case "place" -> placeLayer(feature, zoom);
            default -> null;
        };
    }

    private static String waterLayer(Map<String, Object> tags) {
        if ("tunnel".equals(tags.get("brunnel"))) return null;
        return FLAT_WATER.contains(String.valueOf(tags.get("class"))) ? "water" : "river_pond";
    }

    /** Borders between states stay in one layer: only the countries' are drawn on land alone (#483). */
    private static String drawnBorder(Map<String, Object> tags, int zoom) {
        String layer = borderLayer(tags);
        if (!"country".equals(layer)) return layer;
        if (zoom < FIRST_CLAIMED_BORDER_ZOOM && tags.get("claimed_by") != null) return null;
        return tags.get("maritime") instanceof Number maritime && maritime.intValue() == 1 ? "country_sea" : layer;
    }

    private static String placeLayer(VectorTile.Feature feature, int zoom) {
        int rank = ((Number) feature.tags().get("rank")).intValue();
        if ("city".equals(feature.tags().get("class"))) {
            if (rank > LARGE_CITY_RANK) return "city";
            return zoom <= LAST_LARGE_CITY_ZOOM ? "city_large" : null;
        }
        if (!"country".equals(feature.tags().get("class"))) return null;
        if (rank > MAJOR_COUNTRY_RANK) return "country_minor";
        return zoom <= LAST_MAJOR_COUNTRY_ZOOM ? "country_major" : null;
    }

    /**
     * A place's names as the map shows them, in Latin letters only: name is English where the place has it, and
     * name:<language> is there only where it is another.
     */
    private Map<String, Object> label(VectorTile.Feature feature) {
        if (!feature.layer().equals("place")) return Map.of();
        Map<String, Object> tags = feature.tags();
        Object name = tags.containsKey("name:nonlatin") ? tags.get("name:latin")
                : tags.getOrDefault("name_en", tags.get("name"));
        if (name == null) return Map.of();
        Map<String, Object> label = new LinkedHashMap<>();
        label.put("name", name);
        for (String language : names.languages()) {
            Object translated = tags.get(LABEL_PREFIX + language);
            if (translated != null && !translated.equals(name)) label.put("name:" + language, translated);
        }
        return label;
    }
}
