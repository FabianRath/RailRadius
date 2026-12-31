package com.railradius.service;

import com.railradius.dto.StationLabel;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * One region's files of station names by area (#481), and the numbers they give its stations: the page loads the most
 * important ones ({@code hubs}), those of the next zooms ({@code next.bin}) and then the cells its view shows.
 * Stations are numbered from 0 in the order of the blocks: the hubs, the next ones, then two blocks per cell.
 * <p>
 * {@code frontend/js/station-table.js} reads the packed files. The names in an interface language are files of their
 * own, by number.
 */
final class RegionNames {

    // From which importance (the next stations) a station is a hub, comes with the next zooms, or in its cell's first
    // block: the page's zoom steps (STATION_LABEL_TIERS in frontend/js/map.js)
    static final int HUB_IMPORTANCE = 12;
    static final int NEXT_IMPORTANCE = 8;
    static final int CELL_IMPORTANCE = 4;
    static final int HUB_BLOCK = 0;
    static final int NEXT_BLOCK = 1;
    static final int FIRST_CELL_BLOCK = 2;
    // What a cell's two blocks are named by: the zoom the page needs them from
    private static final int[] CELL_ZOOMS = {8, 10};
    private static final int FIRST_CELL_TIER = 2;
    private static final double HUB_PLACES_PER_DEGREE = 1e5;

    /**
     * @param bounds       west, south, east, north in whole degrees, where the grid of cells and of places starts
     * @param firstNumbers per block its first station's number, and the end
     * @param stations     by number
     * @param files        name → content; the JSON ones not gzipped yet
     */
    record Built(double[] bounds, int[] firstNumbers, List<StationLabel> stations, Map<String, byte[]> files) {}

    private RegionNames() {
    }

    /**
     * @param labels        the region's stations, at least one
     * @param shownByLanguage language → station ID → the name it shows there, where that differs from its own; "" for
     *                      the names every other language shows
     */
    static Built of(List<StationLabel> labels, Map<String, Map<String, String>> shownByLanguage, JsonMapper json) {
        double[] bounds = bounds(labels);
        List<StationLabel> hubs = labels.stream().filter(label -> label.getImportance() >= HUB_IMPORTANCE)
                .map(RegionNames::rounded).toList();
        List<List<StationLabel>> blocks = blocks(labels, bounds);
        StationTablePacker table = new StationTablePacker();
        table.alphabet(labels.stream().map(StationLabel::getName).toList());
        table.numbers(new int[] {blocks.get(NEXT_BLOCK).size()});
        table.numbers(blocks.stream().skip(FIRST_CELL_BLOCK).mapToInt(List::size).toArray());
        byte[] head = table.finish();
        table.learn(hubs, HUB_BLOCK);

        Map<String, byte[]> files = new LinkedHashMap<>();
        List<StationLabel> numbered = new ArrayList<>(hubs);
        StationTablePacker.Block next = table.pack(blocks.get(NEXT_BLOCK),
                PlaceGrid.of(bounds[0], bounds[1], bounds[2], bounds[3]), NEXT_BLOCK);
        files.put("next.bin", file(head, next.places(), next.texts()));
        numbered.addAll(next.stations());
        int[] firstNumbers = new int[blocks.size() + 1];
        firstNumbers[NEXT_BLOCK] = hubs.size();
        firstNumbers[FIRST_CELL_BLOCK] = numbered.size();
        for (int block = FIRST_CELL_BLOCK; block < blocks.size(); block++) {
            if (!blocks.get(block).isEmpty()) {
                int cell = (block - FIRST_CELL_BLOCK) / 2;
                int half = (block - FIRST_CELL_BLOCK) % 2;
                StationTablePacker.Block packed = table.branch().pack(blocks.get(block),
                        PlaceGrid.ofCell(bounds, cell), FIRST_CELL_TIER + half);
                files.put(cell + "-" + CELL_ZOOMS[half] + ".bin", file(packed.places(), packed.texts()));
                numbered.addAll(packed.stations());
            }
            firstNumbers[block + 1] = numbered.size();
        }
        shownByLanguage.forEach((language, shown) ->
                addNames(files, language, bounds, numbered, hubs.size(), shown, json));
        return new Built(bounds, firstNumbers, List.copyOf(numbered), files);
    }

    /** The stations of each block but the hubs', whose block is left empty, in the order of the labels. */
    private static List<List<StationLabel>> blocks(List<StationLabel> labels, double[] bounds) {
        List<List<StationLabel>> blocks = IntStream.range(0, FIRST_CELL_BLOCK + 2 * PlaceGrid.cellCount(bounds))
                .<List<StationLabel>>mapToObj(block -> new ArrayList<>()).toList();
        for (StationLabel label : labels) {
            if (label.getImportance() >= HUB_IMPORTANCE) continue;
            int cell = PlaceGrid.cellOf(bounds, label.getLatitude(), label.getLongitude());
            int block = label.getImportance() >= NEXT_IMPORTANCE ? NEXT_BLOCK
                    : FIRST_CELL_BLOCK + 2 * cell + (label.getImportance() >= CELL_IMPORTANCE ? 0 : 1);
            blocks.get(block).add(label);
        }
        return blocks;
    }

    private static double[] bounds(List<StationLabel> labels) {
        return new double[] {
            Math.floor(labels.stream().mapToDouble(StationLabel::getLongitude).min().orElseThrow()),
            Math.floor(labels.stream().mapToDouble(StationLabel::getLatitude).min().orElseThrow()),
            Math.ceil(labels.stream().mapToDouble(StationLabel::getLongitude).max().orElseThrow()),
            Math.ceil(labels.stream().mapToDouble(StationLabel::getLatitude).max().orElseThrow())};
    }

    private static StationLabel rounded(StationLabel label) {
        return new StationLabel(label.getId(), label.getName(), label.getCountry(), rounded(label.getLatitude()),
                rounded(label.getLongitude()), label.getImportance());
    }

    private static double rounded(double degrees) {
        return Math.round(degrees * HUB_PLACES_PER_DEGREE) / HUB_PLACES_PER_DEGREE;
    }

    /** The hubs file and the names file of a language: {@code hubs-de.json}, {@code hubs.json} without one. */
    private static void addNames(Map<String, byte[]> files, String language, double[] bounds,
                                 List<StationLabel> numbered, int hubCount, Map<String, String> shown,
                                 JsonMapper json) {
        List<StationLabel> hubs = numbered.subList(0, hubCount);
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("bounds", bounds);
        content.put("names", hubs.stream().map(StationLabel::getName).collect(Collectors.joining("\n")));
        content.put("countries", hubs.stream()
                .map(hub -> hub.getCountry() == null ? StationTablePacker.NO_COUNTRY : hub.getCountry())
                .collect(Collectors.joining()));
        content.put("importance", hubs.stream().map(StationLabel::getImportance).toList());
        content.put("latitudes", hubs.stream().map(StationLabel::getLatitude).toList());
        content.put("longitudes", hubs.stream().map(StationLabel::getLongitude).toList());
        content.put("shown", shownByNumber(numbered, 0, hubCount, shown));
        String suffix = language.isEmpty() ? ".json" : "-" + language + ".json";
        files.put("hubs" + suffix, json.writeValueAsBytes(content));
        files.put("names" + suffix, json.writeValueAsBytes(
                shownByNumber(numbered, hubCount, numbered.size(), shown)));
    }

    private static Map<Integer, String> shownByNumber(List<StationLabel> numbered, int from, int to,
                                                      Map<String, String> shown) {
        Map<Integer, String> byNumber = new LinkedHashMap<>();
        for (int number = from; number < to; number++) {
            String name = shown.get(numbered.get(number).getId());
            if (name != null) byNumber.put(number, name);
        }
        return byNumber;
    }

    /** The parts, after the lengths of the first two; one that isn't there is empty. */
    private static byte[] file(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < 2; i++) {
            out.write(parts[i].length >> 16);
            out.write(parts[i].length >> 8);
            out.write(parts[i].length);
        }
        for (byte[] part : parts) out.writeBytes(part);
        return NumberCoder.sealed(out.toByteArray());
    }
}
