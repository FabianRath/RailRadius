package com.railradius.service;

import com.railradius.util.Coordinates;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.stream.IntStream;

/**
 * The way along the tracks between two stations (#110): the shortest path on the {@link TrackNetwork} from the track
 * near one station to the track near the other, searched with A* over the junctions (#112). A station reaches the
 * junctions at both ends of each chain near it; two stations on one chain also have the way along it. A path far
 * longer than the straight line is taken for no match, since a train between two consecutive stops runs near the
 * straight line, and the bound keeps a search that finds no track from walking the whole network. Track other than
 * rail costs more (#114, #129: {@link TrackNetwork.Kind}), so a main line train keeps to its rail where a light rail
 * or tram line runs beside it.
 */
final class TrackRoutes {

    static final double SNAP_RADIUS_METERS = 400;
    // Reaching the track from the station costs more than riding along it, so the nearest track wins over a
    // shorter ride from a track farther away (a parallel line next to the station)
    private static final double SNAP_COST_FACTOR = 3;
    private static final double MAX_DETOUR_FACTOR = 3;
    private static final double MAX_DETOUR_EXTRA_METERS = 10_000;
    private static final int NO_CHAIN = -1;

    private TrackRoutes() {
    }

    /** A point of the track a station reaches, with the cost of reaching it from the station. */
    private record Snap(int point, double costMeters) {
    }

    /** Along the chain from one position to another; NO_CHAIN stays at a junction. */
    private record Piece(int chain, int fromPosition, int toPosition) {
    }

    /** A way between a station and a junction, or between the two stations. */
    private record Access(Piece piece, double costMeters) {
    }

    /** How the search reached a junction: from the previous junction (or the station: -1) along the piece. */
    private record Step(int previousJunction, Piece piece) {
    }

    private record Entry(double estimateMeters, double costMeters, int junction) {
    }

    /**
     * The points along the track from the first station to the second; empty without such a path. No points if both
     * stations lie between the same two neighbouring ones: the track between them is straight.
     */
    static Optional<int[]> route(TrackNetwork network, double fromLat, double fromLon, double toLat, double toLon) {
        List<TrackNetwork.Passing> fromPassings =
                network.passingsBetweenPoints(fromLat, fromLon, SNAP_RADIUS_METERS);
        List<TrackNetwork.Passing> toPassings = network.passingsBetweenPoints(toLat, toLon, SNAP_RADIUS_METERS);
        if (shareAPiece(fromPassings, toPassings)) return Optional.of(new int[0]);
        List<Snap> sources = snaps(network, fromLat, fromLon, fromPassings);
        List<Snap> targets = snaps(network, toLat, toLon, toPassings);
        if (sources.isEmpty() || targets.isEmpty()) return Optional.empty();
        double maxCostMeters = Coordinates.distanceMeters(fromLat, fromLon, toLat, toLon) * MAX_DETOUR_FACTOR
                + MAX_DETOUR_EXTRA_METERS;
        Map<Integer, double[]> chainOffsets = new HashMap<>();
        Map<Integer, Access> starts = accesses(network, sources, true, chainOffsets);
        Map<Integer, Access> ends = accesses(network, targets, false, chainOffsets);
        Access direct = direct(network, sources, targets, chainOffsets);
        double directMeters = direct == null ? Double.POSITIVE_INFINITY : direct.costMeters;
        Map<Integer, Step> steps = new HashMap<>();
        int bestJunction = search(network, starts, ends, directMeters, maxCostMeters, toLat, toLon, steps);
        if (bestJunction >= 0) return Optional.of(path(network, steps, bestJunction, ends.get(bestJunction).piece));
        if (directMeters > maxCostMeters) return Optional.empty();
        IntStream.Builder points = IntStream.builder();
        addPoints(network, direct.piece, points, -1);
        return Optional.of(points.build().toArray());
    }

    /**
     * A* from the junctions the first station reaches: the junction the cheapest path to the second station leaves
     * the junctions at, recording in steps how the search reached each junction; -1 if no path beats bestMeters.
     */
    private static int search(TrackNetwork network, Map<Integer, Access> starts, Map<Integer, Access> ends,
                              double bestMeters, double maxCostMeters, double toLat, double toLon,
                              Map<Integer, Step> steps) {
        int bestJunction = -1;
        Map<Integer, Double> costs = new HashMap<>();
        PriorityQueue<Entry> queue = new PriorityQueue<>((a, b) -> Double.compare(a.estimateMeters, b.estimateMeters));
        starts.forEach((junction, access) -> {
            costs.put(junction, access.costMeters);
            steps.put(junction, new Step(-1, access.piece));
            queue.add(new Entry(access.costMeters + remainingMeters(network, junction, toLat, toLon),
                    access.costMeters, junction));
        });
        while (!queue.isEmpty()) {
            Entry entry = queue.poll();
            if (entry.estimateMeters >= bestMeters) break;
            if (entry.costMeters > costs.get(entry.junction)) continue;
            Access end = ends.get(entry.junction);
            if (end != null && entry.costMeters + end.costMeters < bestMeters
                    && entry.costMeters + end.costMeters <= maxCostMeters) {
                bestMeters = entry.costMeters + end.costMeters;
                bestJunction = entry.junction;
            }
            network.forEachChain(entry.junction, chain -> {
                int next = network.otherEnd(chain, entry.junction);
                double cost = entry.costMeters + costFactor(network, chain) * network.chainMeters(chain);
                if (cost > maxCostMeters || cost >= costs.getOrDefault(next, Double.POSITIVE_INFINITY)) return;
                costs.put(next, cost);
                boolean forward = network.chainFrom(chain) == entry.junction;
                int last = network.lastPosition(chain);
                steps.put(next, new Step(entry.junction, new Piece(chain, forward ? 0 : last, forward ? last : 0)));
                queue.add(new Entry(cost + remainingMeters(network, next, toLat, toLon), cost, next));
            });
        }
        return bestJunction;
    }

    private static boolean shareAPiece(List<TrackNetwork.Passing> some, List<TrackNetwork.Passing> others) {
        return some.stream().anyMatch(a -> others.stream()
                .anyMatch(b -> a.chain() == b.chain() && a.position() == b.position()));
    }

    /**
     * The points near the station, and both ends of each piece that passes it far from its ends (#368), each with the
     * cost of reaching it from the station.
     */
    private static List<Snap> snaps(TrackNetwork network, double lat, double lon,
                                    List<TrackNetwork.Passing> passings) {
        List<Snap> snaps = new ArrayList<>();
        network.forEachPointNear(lat, lon, SNAP_RADIUS_METERS, point -> snaps.add(new Snap(point,
                SNAP_COST_FACTOR * Coordinates.distanceMeters(lat, lon, network.lat(point), network.lon(point)))));
        for (TrackNetwork.Passing passing : passings) {
            int before = network.pointAt(passing.chain(), passing.position());
            int after = network.pointAt(passing.chain(), passing.position() + 1);
            double reachMeters = SNAP_COST_FACTOR * passing.distanceMeters();
            double pieceMeters = costFactor(network, passing.chain()) * network.distanceMeters(before, after);
            snaps.add(new Snap(before, reachMeters + passing.share() * pieceMeters));
            snaps.add(new Snap(after, reachMeters + (1 - passing.share()) * pieceMeters));
        }
        return snaps;
    }

    /**
     * The cheapest way between the station and each junction it reaches: a junction near it directly, the two ends
     * of a chain near it along that chain. Leaving runs from the station to the junction, else the other way.
     */
    private static Map<Integer, Access> accesses(TrackNetwork network, List<Snap> snaps, boolean leaving,
                                                 Map<Integer, double[]> chainOffsets) {
        Map<Integer, Access> accesses = new HashMap<>();
        for (Snap snap : snaps) {
            if (network.isJunction(snap.point)) {
                keepCheaper(accesses, snap.point, new Access(new Piece(NO_CHAIN, 0, 0), snap.costMeters));
                continue;
            }
            int chain = network.chainOf(snap.point);
            int position = network.positionOf(chain, snap.point);
            double[] offsets = chainOffsets.computeIfAbsent(chain, c -> offsetsMeters(network, c));
            for (int end : new int[] {0, network.lastPosition(chain)}) {
                Piece piece = leaving ? new Piece(chain, position, end) : new Piece(chain, end, position);
                double cost = snap.costMeters + Math.abs(offsets[end] - offsets[position]);
                keepCheaper(accesses, network.pointAt(chain, end), new Access(piece, cost));
            }
        }
        return accesses;
    }

    private static void keepCheaper(Map<Integer, Access> accesses, int junction, Access access) {
        accesses.merge(junction, access, (a, b) -> a.costMeters <= b.costMeters ? a : b);
    }

    /** The cheapest way along one chain that both stations are near, without passing a junction; null if none. */
    private static Access direct(TrackNetwork network, List<Snap> sources, List<Snap> targets,
                                 Map<Integer, double[]> chainOffsets) {
        Map<Integer, List<Snap>> sourcesByChain = new HashMap<>();
        for (Snap source : sources) {
            if (network.isJunction(source.point)) continue;
            sourcesByChain.computeIfAbsent(network.chainOf(source.point), c -> new ArrayList<>()).add(source);
        }
        Access best = null;
        for (Snap target : targets) {
            if (network.isJunction(target.point)) continue;
            int chain = network.chainOf(target.point);
            int targetPosition = network.positionOf(chain, target.point);
            double[] offsets = chainOffsets.computeIfAbsent(chain, c -> offsetsMeters(network, c));
            for (Snap source : sourcesByChain.getOrDefault(chain, List.of())) {
                int sourcePosition = network.positionOf(chain, source.point);
                double cost = source.costMeters + target.costMeters
                        + Math.abs(offsets[targetPosition] - offsets[sourcePosition]);
                if (best == null || cost < best.costMeters) {
                    best = new Access(new Piece(chain, sourcePosition, targetPosition), cost);
                }
            }
        }
        return best;
    }

    /** What riding along the chain costs up to each of its positions. */
    private static double[] offsetsMeters(TrackNetwork network, int chain) {
        double factor = costFactor(network, chain);
        double[] offsets = new double[network.lastPosition(chain) + 1];
        for (int position = 1; position < offsets.length; position++) {
            offsets[position] = offsets[position - 1] + factor
                    * network.distanceMeters(network.pointAt(chain, position - 1), network.pointAt(chain, position));
        }
        return offsets;
    }

    private static double costFactor(TrackNetwork network, int chain) {
        return network.kind(chain).costFactor;
    }

    /** Never more than the rest of the way: a target point lies within the snap radius, or costs its way there. */
    private static double remainingMeters(TrackNetwork network, int junction, double toLat, double toLon) {
        double straight = Coordinates.distanceMeters(network.lat(junction), network.lon(junction), toLat, toLon);
        return Math.max(0, straight - SNAP_RADIUS_METERS);
    }

    /** The points from the station over the junctions the steps passed to the last one, then to the station. */
    private static int[] path(TrackNetwork network, Map<Integer, Step> steps, int lastJunction, Piece end) {
        List<Integer> junctions = new ArrayList<>();
        for (int junction = lastJunction; junction >= 0; junction = steps.get(junction).previousJunction) {
            junctions.add(junction);
        }
        IntStream.Builder points = IntStream.builder();
        int lastPoint = -1;
        for (int junction : junctions.reversed()) {
            lastPoint = addPoints(network, steps.get(junction).piece, points, lastPoint);
            if (junction != lastPoint) points.add(junction);
            lastPoint = junction;
        }
        addPoints(network, end, points, lastPoint);
        return points.build().toArray();
    }

    /** Adds the piece's points, but not a first one equal to lastPoint; returns the last point added. */
    private static int addPoints(TrackNetwork network, Piece piece, IntStream.Builder points, int lastPoint) {
        if (piece.chain == NO_CHAIN) return lastPoint;
        int step = piece.toPosition >= piece.fromPosition ? 1 : -1;
        for (int position = piece.fromPosition; ; position += step) {
            int point = network.pointAt(piece.chain, position);
            if (point != lastPoint) points.add(point);
            lastPoint = point;
            if (position == piece.toPosition) return lastPoint;
        }
    }
}
