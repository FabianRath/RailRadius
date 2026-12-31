package com.railradius.service;

import com.railradius.dto.StationLabel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;

/**
 * Packs the blocks of a region's table of station names, each from what those before it taught: {@code Table} of
 * {@code frontend/js/station-table.js} unpacks them, computing what is computed here, so neither may change alone.
 * A name is told letter by letter, predicted from the names of the stations nearest to it.
 */
final class StationTablePacker {

    private static final int NAME = 1;
    private static final int COUNTRY = 3;
    private static final int IMPORTANCE = 4;
    private static final int COUNT = 5;
    private static final int LETTER = 6;
    private static final int NEW_COUNTRY = 7;
    private static final int TABLE_BITS = 18;
    private static final int NEAR_COUNT = 8;
    private static final int LONGEST_NAME = 300;
    private static final double SQUARE_DEGREES = 0.4;
    private static final int SQUARES_ACROSS = 4096;
    private static final int[] REACHES = {1, 4, 12};
    // A station at sea or outside the covered countries has no country, a code of no country stands for it
    static final String NO_COUNTRY = "ZZ";

    /** A block's places and texts, packed apart, and its stations in their order there. */
    record Block(byte[] places, byte[] texts, List<StationLabel> stations) {}

    /** What the stations after it learn from a station. */
    private record Shown(int[] letters, String country, double latitude, double longitude) {}

    private final NumberCoder coder;
    private final List<Shown> shown;
    private final List<String> countries;
    private Alphabet alphabet;
    private final Map<Integer, List<Shown>> squares = new HashMap<>();
    private int squared;

    StationTablePacker() {
        this(new NumberCoder(TABLE_BITS), new ArrayList<>(), new ArrayList<>(), null);
    }

    private StationTablePacker(NumberCoder coder, List<Shown> shown, List<String> countries, Alphabet alphabet) {
        this.coder = coder;
        this.shown = shown;
        this.countries = countries;
        this.alphabet = alphabet;
    }

    /** A table that goes on from here on its own. */
    StationTablePacker branch() {
        return new StationTablePacker(coder.branch(), new ArrayList<>(shown), new ArrayList<>(countries), alphabet);
    }

    /** Packs the letters the names use, each with a code of few decisions for the frequent ones. */
    void alphabet(List<String> names) {
        alphabet = Alphabet.of(names);
        coder.number(LETTER, alphabet.lengths.size(), 0, 1, 1);
        int letterBefore = 0;
        int lengthBefore = 0;
        for (Map.Entry<Integer, Integer> entry : alphabet.lengths.entrySet()) {
            coder.number(LETTER, entry.getKey() - letterBefore, 1, 2, 2);
            coder.number(LETTER, entry.getValue(), 2, 3, NumberCoder.hash(3, lengthBefore));
            letterBefore = entry.getKey();
            lengthBefore = entry.getValue();
        }
    }

    /** Numbers such as how many stations each block has, mostly small. */
    void numbers(int[] values) {
        for (int i = 0; i < values.length; i++) {
            coder.number(COUNT, values[i], 0, i > 0 ? Math.min(values[i - 1], 30) : 0,
                    i > 1 ? Math.min(values[i - 2], 30) : 0);
        }
    }

    /** What was packed since the last call. */
    byte[] finish() {
        return coder.finish();
    }

    /** Learns from stations that go out as plain text, as unpacking them would teach. */
    void learn(List<StationLabel> stations, int tier) {
        stations.forEach(station -> texts(station, station.getLatitude(), station.getLongitude(), tier));
        coder.finish();
    }

    /** The stations' block; from their places as unpacked, which are those of the grid. */
    Block pack(List<StationLabel> stations, PlaceGrid grid, int tier) {
        int[] rows = new int[stations.size()];
        int[] columns = new int[stations.size()];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = grid.row(stations.get(i).getLatitude());
            columns[i] = grid.column(stations.get(i).getLongitude(), rows[i]);
        }
        int[] order = PlaceSet.pack(coder, grid, rows, columns, tier);
        byte[] places = coder.finish();
        List<StationLabel> ordered = new ArrayList<>(stations.size());
        for (int i : order) {
            ordered.add(stations.get(i));
            texts(stations.get(i), grid.latitudeOf(rows[i]), grid.longitudeOf(columns[i], rows[i]), tier);
        }
        return new Block(places, coder.finish(), ordered);
    }

    private void texts(StationLabel station, double latitude, double longitude, int tier) {
        List<Shown> near = nearest(latitude, longitude);
        String country = station.getCountry() == null ? NO_COUNTRY : station.getCountry();
        country(country, near);
        coder.number(IMPORTANCE, station.getImportance(), 0, tier, NumberCoder.hash(tier, countries.indexOf(country)));
        int[] letters = name(station.getName(), countries.indexOf(country), near);
        shown.add(new Shown(letters, country, latitude, longitude));
    }

    private void country(String country, List<Shown> near) {
        String usual = near.isEmpty() ? null : near.getFirst().country();
        int agreeing = (int) near.stream().filter(other -> other.country().equals(usual)).count();
        int own = countries.indexOf(usual);
        if (usual != null) {
            int second = near.size() > 1 && near.get(1).country().equals(usual) ? 1 : 0;
            coder.decide(COUNTRY, 1, country.equals(usual), 0, NumberCoder.hash(own, agreeing),
                    NumberCoder.hash(second, own), agreeing);
            if (country.equals(usual)) return;
        }
        int number = countries.indexOf(country);
        if (number < 0) number = countries.size();
        coder.number(NEW_COUNTRY, number, 0, own, 99);
        if (number == countries.size()) {
            countries.add(country);
            coder.even(country.charAt(0) - 'A', 26);
            coder.even(country.charAt(1) - 'A', 26);
        }
    }

    /** The shown stations nearest to the place, the nearest first. */
    private List<Shown> nearest(double latitude, double longitude) {
        for (; squared < shown.size(); squared++) {
            Shown other = shown.get(squared);
            squares.computeIfAbsent(square(other.latitude()) * SQUARES_ACROSS + square(other.longitude()),
                    key -> new ArrayList<>()).add(other);
        }
        int up = square(latitude);
        int right = square(longitude);
        double narrow = PlaceGrid.cosine(latitude);
        record Away(Shown other, double squared) {}
        List<Away> found = new ArrayList<>();
        for (int reach : REACHES) {
            found.clear();
            for (int i = -reach; i <= reach; i++) {
                for (int j = -reach; j <= reach; j++) {
                    for (Shown other : squares.getOrDefault((up + i) * SQUARES_ACROSS + right + j, List.of())) {
                        double north = other.latitude() - latitude;
                        double east = (other.longitude() - longitude) * narrow;
                        found.add(new Away(other, north * north + east * east));
                    }
                }
            }
            if (found.size() >= NEAR_COUNT) break;
        }
        return found.stream().sorted(Comparator.comparingDouble(Away::squared)).limit(NEAR_COUNT).map(Away::other)
                .toList();
    }

    private static int square(double degrees) {
        return (int) Math.floor(degrees / SQUARE_DEGREES);
    }

    /** Packs the name and returns its letters as unpacked. */
    private int[] name(String name, int country, List<Shown> near) {
        int[] text = name.codePoints().toArray();
        int wordStart = 0;
        int wordBefore = 0;
        for (int at = 0;; at++) {
            int a = at > 0 ? text[at - 1] : 0;
            int b = at > 1 ? text[at - 2] : 0;
            int two = NumberCoder.hash(a, b);
            int three = NumberCoder.hash(two, at > 2 ? text[at - 3] : 0);
            int four = NumberCoder.hash(three, at > 3 ? text[at - 4] : 0);
            int word = 0;
            for (int i = wordStart; i < at; i++) word = NumberCoder.hash(word, text[i]);
            // The letter another name has after the same start of a word, and one more if they differ
            int guess = 0;
            int other = 0;
            int votes = 0;
            for (Shown station : near) {
                int next = following(station.letters(), text, wordStart, at);
                if (next < 0) continue;
                if (guess == 0) guess = next + 1;
                else if (next + 1 != guess && other == 0) other = next + 1;
                if (next + 1 == guess) votes++;
            }
            int place = Math.min(at - wordStart, 7);
            int[] contexts = {NumberCoder.hash(country, place == 0 ? 1 : 0), a, NumberCoder.hash(country, two), two,
                three, NumberCoder.hash(country, three), four, NumberCoder.hash(word, country),
                NumberCoder.hash(word, wordBefore),
                NumberCoder.hash(guess, Math.min(votes, 3) * 4 + Math.min(place, 3)),
                NumberCoder.hash(NumberCoder.hash(guess, other), a), NumberCoder.hash(country, Math.min(at, 24))};
            int letter = at < text.length ? text[at] : 0;
            letter(letter, guess == 0 ? place : 8 + 8 * Math.min(votes, 3) + place, contexts);
            if (letter == 0 || at > LONGEST_NAME) return Arrays.copyOf(text, at);
            if (!isLetter(letter)) {
                wordBefore = word;
                wordStart = at + 1;
            }
        }
    }

    private void letter(int letter, int choice, int[] contexts) {
        int length = alphabet.lengths.get(letter);
        long code = alphabet.codes.get(letter);
        int node = 0;
        for (int i = 0; i < length; i++) {
            int bit = (int) (code >>> length - 1 - i & 1);
            coder.decide(NAME, node + 1, bit == 1, choice, contexts);
            if (i < length - 1) node = alphabet.nodes.get(node)[bit];
        }
    }

    private static boolean isLetter(int letter) {
        return letter >= 0x80 || Character.isLetterOrDigit(letter);
    }

    /** The letter after the same start of a word in another name, 0 at its end, -1 without one. */
    private static int following(int[] letters, int[] text, int wordStart, int at) {
        int length = at - wordStart;
        for (int from = 0; from < letters.length; from++) {
            if (from > 0 && isLetter(letters[from - 1])) continue;
            int i = 0;
            while (i < length && from + i < letters.length && letters[from + i] == text[wordStart + i]) i++;
            if (i == length) return from + length < letters.length ? letters[from + length] : 0;
        }
        return -1;
    }

    /**
     * A canonical prefix code of the letters, 0 for a name's end: only the lengths are told, by letter; the codes
     * follow from them. {@code nodes} are those of the codes' tree, numbered as the page numbers them.
     */
    private record Alphabet(Map<Integer, Integer> lengths, Map<Integer, Long> codes, List<int[]> nodes) {

        private record Tree(long count, int made, List<Integer> letters) {}

        static Alphabet of(List<String> names) {
            Map<Integer, Long> counts = new HashMap<>();
            counts.put(0, (long) names.size());
            names.forEach(name -> name.codePoints().forEach(letter -> counts.merge(letter, 1L, Long::sum)));
            Map<Integer, Integer> lengths = codeLengths(counts);
            List<Integer> byLength = lengths.keySet().stream()
                    .sorted(Comparator.<Integer, Integer>comparing(lengths::get).thenComparing(Comparator.naturalOrder()))
                    .toList();
            Map<Integer, Long> codes = new HashMap<>();
            List<int[]> nodes = new ArrayList<>();
            nodes.add(new int[2]);
            long code = -1;
            int lengthBefore = lengths.get(byLength.getFirst());
            for (int letter : byLength) {
                int length = lengths.get(letter);
                code = code + 1 << length - lengthBefore;
                lengthBefore = length;
                codes.put(letter, code);
                int node = 0;
                for (int i = 0; i < length - 1; i++) {
                    int bit = (int) (code >>> length - 1 - i & 1);
                    if (nodes.get(node)[bit] == 0) {
                        nodes.get(node)[bit] = nodes.size();
                        nodes.add(new int[2]);
                    }
                    node = nodes.get(node)[bit];
                }
            }
            return new Alphabet(lengths, codes, nodes);
        }

        /** Huffman's code lengths, in the order of the letters. */
        private static Map<Integer, Integer> codeLengths(Map<Integer, Long> counts) {
            Map<Integer, Integer> lengths = new TreeMap<>();
            PriorityQueue<Tree> trees = new PriorityQueue<>(
                    Comparator.comparingLong(Tree::count).thenComparingInt(Tree::made));
            counts.keySet().stream().sorted().forEach(letter -> {
                lengths.put(letter, 0);
                trees.add(new Tree(counts.get(letter), trees.size(), List.of(letter)));
            });
            for (int made = trees.size(); trees.size() > 1; made++) {
                Tree a = trees.remove();
                Tree b = trees.remove();
                List<Integer> letters = new ArrayList<>(a.letters());
                letters.addAll(b.letters());
                letters.forEach(letter -> lengths.merge(letter, 1, Integer::sum));
                trees.add(new Tree(a.count() + b.count(), made, letters));
            }
            return lengths;
        }
    }
}
