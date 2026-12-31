package com.railradius.service;

import com.railradius.dto.NetworkGraph;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;

/**
 * The positions of the whole network's stations (#488), from the gzipped file that {@code scripts/graph-layout.mjs}
 * writes: a line {@code station ID, tab, x, tab, y} per station. Laying the network out takes too long for the server,
 * so the file outlives the weekly data refresh: a station it lacks is placed by the stations it is linked to.
 */
@Slf4j
@Component
public class NetworkLayouts {

    // The script's link length, for a file that places no two linked stations
    private static final double DEFAULT_SPACING = 30;
    private static final double GOLDEN_ANGLE = Math.PI * (3 - Math.sqrt(5));
    // Between parts the file knows nothing of, in links: wide enough that they never read as linked
    private static final int GAP_SPACINGS = 6;

    private final Path layoutFile;
    private final Path movedStationsFile;
    private boolean warnedMissing;

    @Autowired
    public NetworkLayouts(@Value("${railradius.graph.layout-file:data/graph-layout.tsv.gz}") String layoutFile,
                          @Value(BinaryCacheStore.FILE_SETTING) String storeFile) {
        this(Path.of(layoutFile), Path.of(storeFile).resolveSibling(MovedStations.FILE_NAME));
    }

    NetworkLayouts(Path layoutFile, Path movedStationsFile) {
        this.layoutFile = layoutFile.toAbsolutePath();
        this.movedStationsFile = movedStationsFile;
    }

    private record Position(double x, double y) {}

    /** The graph's stations as they are placed so far, and each one's neighbours. */
    private record Placing(List<NetworkGraph.Station> stations, int[][] neighbours, Position[] positions) {}

    /** {@code x, y} for each station of the graph in its order, in whole numbers; empty without a readable file. */
    synchronized Optional<int[]> positions(NetworkGraph graph) {
        try {
            Map<String, Position> file = read(layoutFile);
            return Optional.of(place(graph, file, MovedStations.read(movedStationsFile)));
        } catch (NoSuchFileException e) {
            if (!warnedMissing) {
                log.warn("No layout of the whole network, /api/graph/layout answers 404 (scripts/graph-layout.mjs): {}",
                        layoutFile);
                warnedMissing = true;
            }
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Could not read the network's layout, /api/graph/layout answers 404: {}", layoutFile, e);
        }
        return Optional.empty();
    }

    private static Map<String, Position> read(Path file) throws IOException {
        Map<String, Position> positions = new HashMap<>();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8))) {
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                String[] fields = line.split("\t");
                if (fields.length != 3) throw new IllegalArgumentException("Not an ID, x and y: " + line);
                positions.put(fields[0], new Position(Integer.parseInt(fields[1]), Integer.parseInt(fields[2])));
            }
        }
        return positions;
    }

    private static int[] place(NetworkGraph graph, Map<String, Position> file, Map<String, String> moved) {
        Placing placing = new Placing(graph.getStations(), neighbours(graph),
                new Position[graph.getStations().size()]);
        placeKnown(placing, file, moved);
        double spacing = spacing(placing);
        placeBesideNeighbours(placing, spacing);
        placeNewParts(placing, spacing);
        return Arrays.stream(placing.positions())
                .flatMapToInt(at -> IntStream.of((int) Math.round(at.x()), (int) Math.round(at.y())))
                .toArray();
    }

    private static int[][] neighbours(NetworkGraph graph) {
        List<List<Integer>> neighbours = new ArrayList<>();
        graph.getStations().forEach(station -> neighbours.add(new ArrayList<>()));
        int[] links = graph.getLinks();
        for (int link = 0; link < links.length; link += 2) {
            neighbours.get(links[link]).add(links[link + 1]);
            neighbours.get(links[link + 1]).add(links[link]);
        }
        return neighbours.stream().map(of -> of.stream().mapToInt(Integer::intValue).toArray()).toArray(int[][]::new);
    }

    /** By the station's ID, else by an ID the file has that stands for it now (feeds rename their stops). */
    private static void placeKnown(Placing placing, Map<String, Position> file, Map<String, String> moved) {
        Map<String, Integer> indexes = new HashMap<>();
        for (int index = 0; index < placing.positions().length; index++) {
            String id = placing.stations().get(index).getId();
            indexes.put(id, index);
            placing.positions()[index] = file.get(id);
        }
        moved.forEach((oldId, id) -> {
            Integer index = indexes.get(id);
            if (index != null && placing.positions()[index] == null) placing.positions()[index] = file.get(oldId);
        });
    }

    /** The median length of the links the file places both ends of, so new stations fit the picture's scale. */
    private static double spacing(Placing placing) {
        Position[] positions = placing.positions();
        double[] lengths = IntStream.range(0, positions.length)
                .filter(station -> positions[station] != null)
                .boxed()
                .flatMapToDouble(station -> Arrays.stream(placing.neighbours()[station])
                        .filter(other -> positions[other] != null)
                        .mapToDouble(other -> Math.hypot(positions[other].x() - positions[station].x(),
                                positions[other].y() - positions[station].y())))
                .sorted()
                .toArray();
        double median = lengths.length == 0 ? 0 : lengths[lengths.length / 2];
        return median > 0 ? median : DEFAULT_SPACING;
    }

    /**
     * Ring by ring outwards from the placed stations, so the order of the stations doesn't matter: each new one goes
     * one link from the middle of its placed neighbours, in a direction its ID gives.
     */
    private static void placeBesideNeighbours(Placing placing, double spacing) {
        Position[] positions = placing.positions();
        int[] ring = IntStream.range(0, positions.length)
                .filter(station -> positions[station] == null && anyPlaced(placing, station))
                .toArray();
        while (ring.length > 0) {
            Position[] next = Arrays.stream(ring)
                    .mapToObj(station -> beside(placing, station, spacing))
                    .toArray(Position[]::new);
            for (int i = 0; i < ring.length; i++) positions[ring[i]] = next[i];
            ring = Arrays.stream(ring)
                    .flatMap(station -> Arrays.stream(placing.neighbours()[station]))
                    .filter(station -> positions[station] == null)
                    .distinct()
                    .toArray();
        }
    }

    private static boolean anyPlaced(Placing placing, int station) {
        return Arrays.stream(placing.neighbours()[station]).anyMatch(other -> placing.positions()[other] != null);
    }

    private static Position beside(Placing placing, int station, double spacing) {
        List<Position> placed = Arrays.stream(placing.neighbours()[station])
                .mapToObj(other -> placing.positions()[other])
                .filter(position -> position != null)
                .toList();
        double x = placed.stream().mapToDouble(Position::x).average().orElseThrow();
        double y = placed.stream().mapToDouble(Position::y).average().orElseThrow();
        double angle = Math.toRadians(Math.floorMod(placing.stations().get(station).getId().hashCode(), 360));
        return new Position(x + spacing * Math.cos(angle), y + spacing * Math.sin(angle));
    }

    /**
     * The parts without a placed station, such as a new country's: each a disc, its stations on a spiral in the order
     * of their links, the discs in rows below the picture, largest first.
     */
    private static void placeNewParts(Placing placing, double spacing) {
        List<List<Integer>> parts = unplacedParts(placing);
        if (parts.isEmpty()) return;
        List<Position> placed = Arrays.stream(placing.positions()).filter(position -> position != null).toList();
        double left = placed.stream().mapToDouble(Position::x).min().orElse(0);
        double right = placed.stream().mapToDouble(Position::x).max().orElse(0);
        double gap = GAP_SPACINGS * spacing;
        double top = placed.stream().mapToDouble(Position::y).max().orElse(-gap) + gap;
        double rowWidth = Math.max(right - left, 2 * radius(parts.getFirst(), spacing));
        double used = 0;
        double rowHeight = 0;
        for (List<Integer> part : parts) {
            double radius = radius(part, spacing);
            if (used > 0 && used + 2 * radius > rowWidth) {
                used = 0;
                top += rowHeight + gap;
                rowHeight = 0;
            }
            spiral(placing, part, new Position(left + used + radius, top + radius), spacing);
            used += 2 * radius + gap;
            rowHeight = Math.max(rowHeight, 2 * radius);
        }
    }

    private static List<List<Integer>> unplacedParts(Placing placing) {
        boolean[] seen = new boolean[placing.positions().length];
        List<List<Integer>> parts = new ArrayList<>();
        for (int start = 0; start < seen.length; start++) {
            if (seen[start] || placing.positions()[start] != null) continue;
            seen[start] = true;
            List<Integer> part = new ArrayList<>(List.of(start));
            for (int i = 0; i < part.size(); i++) {
                for (int other : placing.neighbours()[part.get(i)]) {
                    if (seen[other]) continue;
                    seen[other] = true;
                    part.add(other);
                }
            }
            parts.add(part);
        }
        parts.sort(Comparator.<List<Integer>>comparingInt(List::size).reversed());
        return parts;
    }

    private static double radius(List<Integer> part, double spacing) {
        return spacing * Math.sqrt(part.size());
    }

    private static void spiral(Placing placing, List<Integer> part, Position centre, double spacing) {
        for (int i = 0; i < part.size(); i++) {
            double distance = spacing * Math.sqrt(i);
            placing.positions()[part.get(i)] = new Position(centre.x() + distance * Math.cos(i * GOLDEN_ANGLE),
                    centre.y() + distance * Math.sin(i * GOLDEN_ANGLE));
        }
    }
}
