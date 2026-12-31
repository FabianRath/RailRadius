import org.locationtech.jts.algorithm.Area;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.CoordinateXY;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Polygon;

import java.util.ArrayList;
import java.util.List;

/**
 * Cuts areas at a box, ring by ring (Sutherland-Hodgman). A ring that leaves the box several times keeps thin joints
 * along the box's edge, which nobody sees as they lie outside the tile. Unlike an overlay it can't fail on the slightly
 * invalid shapes that rounding to the tile's grid makes.
 */
final class EdgeCut {

    private static final GeometryFactory SHAPES = new GeometryFactory();
    private static final int SIDES = 4, FEWEST_POINTS = 4;

    private final double low, high;

    EdgeCut(double low, double high) {
        this.low = low;
        this.high = high;
    }

    /** What lies in the box, null when nothing does. */
    Geometry cut(Geometry areas) {
        List<Polygon> kept = new ArrayList<>();
        for (int g = 0; g < areas.getNumGeometries(); g++) {
            Polygon area = (Polygon) areas.getGeometryN(g);
            LinearRing shell = cut(area.getExteriorRing());
            if (shell == null) continue;
            List<LinearRing> holes = new ArrayList<>();
            for (int h = 0; h < area.getNumInteriorRing(); h++) {
                LinearRing hole = cut(area.getInteriorRingN(h));
                if (hole != null) holes.add(hole);
            }
            kept.add(SHAPES.createPolygon(shell, holes.toArray(LinearRing[]::new)));
        }
        return kept.isEmpty() ? null
                : kept.size() == 1 ? kept.getFirst() : SHAPES.createMultiPolygon(kept.toArray(Polygon[]::new));
    }

    private LinearRing cut(LinearRing ring) {
        List<Coordinate> points = new ArrayList<>(List.of(ring.getCoordinates()));
        points.removeLast();
        for (int side = 0; side < SIDES && !points.isEmpty(); side++) points = cut(points, side);
        if (points.isEmpty()) return null;
        points.add(points.getFirst());
        Coordinate[] closed = points.toArray(Coordinate[]::new);
        return closed.length < FEWEST_POINTS || Area.ofRing(closed) == 0 ? null : SHAPES.createLinearRing(closed);
    }

    private List<Coordinate> cut(List<Coordinate> points, int side) {
        List<Coordinate> kept = new ArrayList<>(points.size() + 2);
        Coordinate last = points.getLast();
        for (Coordinate point : points) {
            if (inside(point, side)) {
                if (!inside(last, side)) add(kept, crossing(last, point, side));
                add(kept, point);
            } else if (inside(last, side)) {
                add(kept, crossing(last, point, side));
            }
            last = point;
        }
        return kept;
    }

    private static void add(List<Coordinate> kept, Coordinate point) {
        if (kept.isEmpty() || !kept.getLast().equals2D(point)) kept.add(point);
    }

    private boolean inside(Coordinate p, int side) {
        return switch (side) {
            case 0 -> p.x >= low;
            case 1 -> p.x <= high;
            case 2 -> p.y >= low;
            default -> p.y <= high;
        };
    }

    private Coordinate crossing(Coordinate a, Coordinate b, int side) {
        double edge = side % 2 == 0 ? low : high;
        return side < 2 ? new CoordinateXY(edge, a.y + (b.y - a.y) * (edge - a.x) / (b.x - a.x))
                : new CoordinateXY(a.x + (b.x - a.x) * (edge - a.y) / (b.y - a.y), edge);
    }
}
