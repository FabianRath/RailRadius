import com.onthegomap.planetiler.VectorTile;
import org.locationtech.jts.algorithm.Orientation;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.io.WKTReader;

import java.util.List;
import java.util.Map;

/** Run by base-tiles-test.sh: joining water keeps its islands, and its rings turned the way a tile reads them. */
class JoinedWaterCheck {

    // Cut down from the sea of tile 11/1093/733: a valid shape whose second island buffer(0) fills
    private static final String SEA = "POLYGON ((105.125 260, 135.75 97.375, 141.5625 99.1875, 132 257.5, 105.125 260),"
            + "(134.6875 160.6875, 133.9375 158.75, 131.875 156.5625, 133.9375 159.6875, 133.5625 161.0625,"
            + " 134.6875 160.6875),"
            + "(124.9375 158.4375, 133.5625 159.875, 133.4375 159.375, 124.9375 158.4375))";
    // Overlaps the sea, as only areas that do are joined
    private static final String LAKE = "POLYGON ((100 250, 110 250, 110 260, 100 260, 100 250))";

    public static void main(String[] args) throws Exception {
        var joined = Class.forName("BaseMapTiles").getDeclaredMethod("joined", List.class);
        joined.setAccessible(true);
        var areas = (List<?>) joined.invoke(null, List.of(water(SEA), water(LAKE)));
        var shape = (Polygon) ((VectorTile.Feature) areas.getFirst()).geometry().decode();
        var island = shape.getFactory().createPoint(new Coordinate(131, 159.3));
        if (areas.size() != 1 || shape.contains(island)) {
            throw new AssertionError("joining water lost an island: " + shape);
        }
        // As the tile format wants it; the readers at hand would not notice
        if (!Orientation.isCCW(shape.getExteriorRing().getCoordinates())) {
            throw new AssertionError("the outer ring turns the wrong way: " + shape);
        }
    }

    private static VectorTile.Feature water(String shape) throws Exception {
        return new VectorTile.Feature("water", 0, VectorTile.encodeGeometry(new WKTReader().read(shape)), Map.of());
    }
}
