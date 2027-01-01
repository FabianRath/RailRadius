package com.railradius.service;

import com.railradius.model.Station;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.function.IntFunction;

/**
 * The order of a store's stations and trips (#486). It follows from what each one is, not from the feeds, so the search,
 * which keeps the first of equally good rides, finds the same after a feed was published with other IDs or in another
 * order. The browser's side must be able to bring a region's file into this order, so the order takes only what that
 * file holds ({@link BrowserDataFile}), and whoever changes it changes the engine's side too
 * (engine/src/updates/order.rs).
 * <p>
 * Stations: by region, then by their IDs' UTF-8 bytes, compared unsigned. A file holds one region. Places play no part,
 * as the browser's file may hold them less exactly than the store.
 * <p>
 * Trips, by the first of these that differs:
 * <ol>
 * <li>their stations' numbers, stop by stop; a trip that ends where the other goes on comes first. So the trips of a
 * region lie together, and those of a line, which the search is quicker on;</li>
 * <li>arrival, then departure, of stop after stop, in seconds; {@link TimetableStore#NO_LEG} before every time;</li>
 * <li>their {@link DataQuality#bits} byte, unsigned;</li>
 * <li>stop by stop whether nobody may board, then whether nobody may leave: where one may comes first;</li>
 * <li>their days, without those the store has dropped ({@link PastDays}): the trip that runs on the first day that only
 * one of the two has comes first ({@link ServiceDays#compareFirstToRun}).</li>
 * </ol>
 * No two trips of a store are alike in all five: {@link MergedTrips} merges such trips, and those {@link RingLaps} makes
 * of one lap run on different days.
 */
final class ContentOrder {

    private ContentOrder() {
    }

    /** The stations, each a number of the network, in the store's order. */
    static int[] stations(int[] numbers, IntFunction<Station> station) {
        record Numbered(int number, String region, byte[] id) {}
        return Arrays.stream(numbers)
                .mapToObj(number -> new Numbered(number, StoreRegion.regionOf(station.apply(number)),
                        station.apply(number).getId().getBytes(StandardCharsets.UTF_8)))
                .sorted(Comparator.comparing(Numbered::region).thenComparing(Numbered::id, Arrays::compareUnsigned))
                .mapToInt(Numbered::number).toArray();
    }

    /** The trips of the parts in the store's order; {@code days} are each one's as the store will hold them. */
    static int[] trips(TimetableStore.Parts parts, int[] trips, IntFunction<ServiceDays> days) {
        Comparator<Integer> order = (a, b) -> compareStops(parts, a, b);
        return Arrays.stream(trips).boxed().parallel()
                .sorted(order.thenComparingInt(trip -> Byte.toUnsignedInt(parts.tripQuality()[trip]))
                        .thenComparing((a, b) -> compareAccess(parts, a, b))
                        .thenComparing((a, b) -> days.apply(a).compareFirstToRun(days.apply(b))))
                .mapToInt(Integer::intValue).toArray();
    }

    /** By the stations of the two trips, then by their times. */
    private static int compareStops(TimetableStore.Parts parts, int a, int b) {
        int[] first = parts.tripFirstEvent();
        int stations = Arrays.compare(parts.evStation(), first[a], first[a + 1],
                parts.evStation(), first[b], first[b + 1]);
        if (stations != 0) return stations;
        // The same stations, so as many stops
        for (int stop = 0; stop < first[a + 1] - first[a]; stop++) {
            int times = Integer.compare(parts.evArrSec()[first[a] + stop], parts.evArrSec()[first[b] + stop]);
            if (times == 0) {
                times = Integer.compare(parts.evDepSec()[first[a] + stop], parts.evDepSec()[first[b] + stop]);
            }
            if (times != 0) return times;
        }
        return 0;
    }

    /** Of two trips with the same stations: no boarding stop by stop, then no alighting. */
    private static int compareAccess(TimetableStore.Parts parts, int a, int b) {
        int firstA = parts.tripFirstEvent()[a];
        int firstB = parts.tripFirstEvent()[b];
        int stops = parts.tripFirstEvent()[a + 1] - firstA;
        EventAccess access = parts.access();
        for (int stop = 0; stop < stops; stop++) {
            int board = Boolean.compare(!access.mayBoard(firstA + stop), !access.mayBoard(firstB + stop));
            if (board != 0) return board;
        }
        for (int stop = 0; stop < stops; stop++) {
            int alight = Boolean.compare(!access.mayAlight(firstA + stop), !access.mayAlight(firstB + stop));
            if (alight != 0) return alight;
        }
        return 0;
    }
}
