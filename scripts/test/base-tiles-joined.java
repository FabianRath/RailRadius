import com.onthegomap.planetiler.VectorTile;
import org.locationtech.jts.algorithm.Orientation;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.io.WKTReader;

import java.util.ArrayList;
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
    // Turned as a tile has it. A union of one area alone hands it back as it came
    private static final String POND = "POLYGON ((10 10, 20 10, 20 20, 10 20, 10 10))";

    public static void main(String[] args) throws Exception {
        var shape = joined(SEA, LAKE);
        var island = new GeometryFactory().createPoint(new Coordinate(131, 159.3));
        if (shape.contains(island)) throw new AssertionError("joining water lost an island: " + shape);
        // As the tile format wants it; the readers at hand would not notice
        for (Polygon area : List.of(shape, joined(POND))) {
            if (!Orientation.isCCW(area.getExteriorRing().getCoordinates())) {
                throw new AssertionError("the outer ring turns the wrong way: " + area);
            }
        }
    }

    /** The one polygon that the profile's joining of water makes of these. */
    private static Polygon joined(String... shapes) throws Exception {
        var join = Class.forName("BaseMapTiles").getDeclaredMethod("joined", List.class, double.class);
        join.setAccessible(true);
        var areas = new ArrayList<VectorTile.Feature>();
        for (String shape : shapes) {
            var geometry = VectorTile.encodeGeometry(new WKTReader().read(shape));
            areas.add(new VectorTile.Feature("water", 0, geometry, Map.of()));
        }
        var result = (List<?>) join.invoke(null, areas, 1.0);
        return (Polygon) ((VectorTile.Feature) result.getFirst()).geometry().decode();
    }
}
