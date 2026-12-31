package com.railradius.service;

import com.railradius.dto.NumberTable;
import com.railradius.dto.StationLabel;
import com.railradius.service.ShownStations.Found;

import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * Packs the stations a search shows by their numbers in the names files ({@link StationNumbering}), with their places,
 * minutes and how often they are reached: a few bytes a station, fewer where the page knows the place.
 * {@code frontend/js/numbered-answer.js} unpacks it. One per answer, as each event is packed with what the ones before
 * taught.
 * <p>
 * Stations are told block by block, as those of an area are reached together and after similar times. A block of which
 * much is reached comes with all its places, so that the page has them for the next searches.
 */
final class NumberedAnswer {

    private static final int FREQUENCY = 0;
    private static final int BLOCK = 1;
    private static final int COUNT = 3;
    private static final int YES_OR_NO = 4;
    private static final int FOUND = 5;
    private static final int MINUTES = 6;
    private static final int STEP = 7;
    // The weights' sets of the three numbers of a frequency, which share a kind
    private static final int DAYS = 0;
    private static final int DEPARTURES = 1;
    private static final int COVERED_DAYS = 2;
    // Keep the contexts of what predicts departures apart
    private static final int SAME_DAYS = 3;
    private static final int EXPECTED = 4;
    private static final int EXPECTED_DAYS = 5;
    private static final int TABLE_BITS = 16;
    private static final int NO_MINUTES = -1;
    // From which share of a block's stations all its places are sent: with more changes to come, more will be reached
    private static final double MUCH = 0.5;
    private static final double MUCH_WITH_CHANGES = 0.3;

    private final StationNumbering numbering;
    private final boolean timed;
    private final double much;
    private final NumberCoder coder = new NumberCoder(TABLE_BITS);
    // By block of the files: its places are with the page, and how many of its stations were told; by number: minutes
    private final BitSet known;
    private final int[] told;
    private final BitSet toldStations = new BitSet();
    private final int[] minutes;
    // Where the block told last ends, and the next one often begins
    private int endBefore;
    private boolean described;

    /** @param known the blocks of the names files whose places the page has */
    NumberedAnswer(StationNumbering numbering, boolean timed, int maxTransfers, BitSet known) {
        this.numbering = numbering;
        this.timed = timed;
        this.much = maxTransfers > 1 ? MUCH_WITH_CHANGES : MUCH;
        this.known = known;
        this.told = new int[numbering.firstNumbers().length - 1];
        this.minutes = new int[numbering.stations().size()];
        Arrays.fill(minutes, NO_MINUTES);
    }

    /** What the numbers are of, for the first packed event; null after. */
    NumberTable tableOnce() {
        if (described) return null;
        described = true;
        return new NumberTable(numbering.version(), numbering.region(), numbering.bounds());
    }

    /** Whether the station has a number, so that {@link #pack} takes it. */
    boolean has(Found found) {
        return found.listed() && numbering.numberOf(found.station().getId()) != StationNumbering.NO_NUMBER;
    }

    private record Numbered(int number, Found found) {}

    /** The stations, all with the same number of changes and new to this answer, in base64. */
    String pack(int transfers, List<Found> stations) {
        List<Numbered> numbered = stations.stream()
                .map(found -> new Numbered(numbering.numberOf(found.station().getId()), found))
                .sorted(Comparator.comparingInt(Numbered::number)).toList();
        boolean anyEstimated = flag(numbered, found -> timed && found.path().estimated());
        boolean anyUntimed = flag(numbered, found -> found.path().untimed());
        // How often all of a search's stations are reached is counted, or of none
        boolean counted = flag(numbered, found -> found.path().frequency().isCounted());
        boolean endsEarly = flag(numbered, found -> found.path().frequency().endsEarly());
        endBefore = 0;
        int next = 0;
        int blockBefore = -1;
        for (int block = 0; next < numbered.size(); block++) {
            int end = next;
            while (end < numbered.size() && numbered.get(end).number() < numbering.firstNumbers()[block + 1]) end++;
            if (end == next) continue;
            coder.number(BLOCK, block - blockBefore, 0, 0, 0);
            blockBefore = block;
            packBlock(block, transfers, numbered.subList(next, end));
            next = end;
        }
        coder.number(BLOCK, 0, 0, 0, 0);
        // A stored result knows of estimated trains in the network reach too, which has no days to estimate
        if (anyEstimated) flags(numbered, found -> found.path().estimated());
        if (anyUntimed) flags(numbered, found -> found.path().untimed());
        if (counted) packFrequencies(transfers, numbered, endsEarly);
        return Base64.getEncoder().encodeToString(NumberCoder.sealed(coder.finish()));
    }

    private boolean flag(List<Numbered> stations, Predicate<Found> holds) {
        boolean any = stations.stream().anyMatch(station -> holds.test(station.found()));
        coder.decide(YES_OR_NO, 1, any, 0, 1, 1);
        return any;
    }

    private void flags(List<Numbered> stations, Predicate<Found> holds) {
        int before = 0;
        for (Numbered station : stations) {
            boolean own = holds.test(station.found());
            coder.decide(YES_OR_NO, 2, own, 0, before, before & 1);
            before = before << 1 & 7 | (own ? 1 : 0);
        }
    }

    private void packBlock(int block, int transfers, List<Numbered> stations) {
        int first = numbering.firstNumbers()[block];
        int size = numbering.firstNumbers()[block + 1] - first;
        if (told[block] == 0) {
            coder.number(COUNT, size, 0, 0, 0);
            coder.number(COUNT, first - endBefore, 0, 2, 2);
        }
        endBefore = first + size;
        told[block] += stations.size();
        boolean placesKnown = known.get(block);
        if (!placesKnown) {
            boolean all = told[block] >= much * size;
            coder.decide(YES_OR_NO, 3, all, 0, 2, 2);
            if (all) {
                places(block, IntStream.range(first, first + size).toArray(), 0);
                known.set(block);
                placesKnown = true;
            }
        }
        packWhich(first, size, transfers, stations);
        if (!placesKnown) places(block, stations.stream().mapToInt(Numbered::number).toArray(), 1);
        if (timed) packMinutes(first, transfers, stations);
    }

    /** Which of the block's stations not told yet, as far as it is not certain. */
    private void packWhich(int first, int size, int transfers, List<Numbered> stations) {
        coder.number(COUNT, stations.size(), 0, 1 + PlaceSet.log2(size), 1);
        int left = stations.size();
        int open = size - toldStations.get(first, first + size).cardinality();
        int share = (int) Math.round((double) left / open * 8);
        int run = 0;
        int next = 0;
        for (int number = first; left > 0 && left < open; number++) {
            if (toldStations.get(number)) continue;
            boolean own = stations.get(next).number() == number;
            int around = 3 * toldBefore(number - 1, first) + toldBefore(number - 2, first);
            coder.decide(FOUND, 1, own, 0, NumberCoder.hash(share, transfers), NumberCoder.hash(share, around),
                    NumberCoder.hash(run, 1), NumberCoder.hash(around, transfers));
            run = (run << 1 | (own ? 1 : 0)) & 7;
            open--;
            if (!own) continue;
            left--;
            next++;
        }
        stations.forEach(station -> toldStations.set(station.number()));
    }

    /** 1 for a station told before, 0 for one not, 2 outside the block. */
    private int toldBefore(int number, int first) {
        if (number < first) return 2;
        return toldStations.get(number) ? 1 : 0;
    }

    /** Each time as its difference to the station's before it in the block. */
    private void packMinutes(int first, int transfers, List<Numbered> stations) {
        int before = NO_MINUTES;
        int second = NO_MINUTES;
        for (Numbered station : stations) {
            int number = station.number();
            int own = station.found().path().durationMinutes();
            int base = number > first && minutes[number - 1] != NO_MINUTES ? minutes[number - 1] : before;
            if (base == NO_MINUTES) {
                coder.number(MINUTES, own, 0, transfers, 1);
            } else {
                int difference = own - base;
                int apart = second == NO_MINUTES ? 0 : Math.abs(base - second);
                coder.number(STEP, difference < 0 ? -2 * difference - 1 : 2 * difference, 0,
                        NumberCoder.hash(transfers, 0), NumberCoder.hash(PlaceSet.log2(base + 1), transfers),
                        NumberCoder.hash(PlaceSet.log2(apart + 1), 1));
            }
            second = before;
            before = own;
            minutes[number] = own;
        }
    }

    /**
     * As the stream's days, departures and coveredDays (#421), each predicted from the station's before: departures
     * above all as often a day as there.
     */
    private void packFrequencies(int transfers, List<Numbered> stations, boolean endsEarly) {
        int days = 0;
        int departures = 0;
        int covered = 0;
        for (Numbered station : stations) {
            Frequency own = station.found().path().frequency();
            coder.number(FREQUENCY, own.days(), DAYS, NumberCoder.hash(days, DAYS), NumberCoder.hash(transfers, DAYS));
            int expected = days == 0 ? 0 : (2 * departures * own.days() + days) / (2 * days);
            boolean asExpected = own.departures() == expected;
            coder.decide(FREQUENCY, 0, asExpected, DEPARTURES,
                    NumberCoder.hash(own.days() == days ? 1 : 0, SAME_DAYS), NumberCoder.hash(rough(expected), EXPECTED));
            if (!asExpected) {
                coder.number(FREQUENCY, own.departures(), DEPARTURES, NumberCoder.hash(rough(expected), DEPARTURES),
                        NumberCoder.hash(own.days(), EXPECTED_DAYS));
            }
            days = own.days();
            departures = own.departures();
            if (!endsEarly) continue;
            coder.number(FREQUENCY, own.coveredDays(), COVERED_DAYS, NumberCoder.hash(covered, COVERED_DAYS));
            covered = own.coveredDays();
        }
    }

    /** A count with its two digits after the first, as a context: the counts near it predict alike. */
    private static int rough(int count) {
        if (count < 4) return count;
        int digits = PlaceSet.log2(count);
        return digits << 2 | count >> digits - 2 & 3;
    }

    /** The places of the block's stations with these numbers; the hubs have no order that follows from them. */
    private void places(int block, int[] numbers, int tier) {
        double[] bounds = numbering.bounds();
        PlaceGrid grid = block < RegionNames.FIRST_CELL_BLOCK
                ? PlaceGrid.of(bounds[0], bounds[1], bounds[2], bounds[3])
                : PlaceGrid.ofCell(bounds, (block - RegionNames.FIRST_CELL_BLOCK) / 2);
        int[] rows = new int[numbers.length];
        int[] columns = new int[numbers.length];
        for (int i = 0; i < numbers.length; i++) {
            StationLabel station = numbering.stations().get(numbers[i]);
            rows[i] = grid.row(station.getLatitude());
            columns[i] = grid.column(station.getLongitude(), rows[i]);
            if (block == RegionNames.HUB_BLOCK) {
                coder.even(rows[i], grid.rows());
                coder.even(columns[i], grid.columns());
            }
        }
        // The other blocks are numbered in the order the set gives, so their stations come out as they went in
        if (block != RegionNames.HUB_BLOCK) PlaceSet.pack(coder, grid, rows, columns, tier);
    }
}
