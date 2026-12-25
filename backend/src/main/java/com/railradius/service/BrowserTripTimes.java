package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The times of the browser file's trips (#49), lossless. Within a trip, each event's arrival and departure is the
 * difference to the trip's previous time, the first one to the trip's base: its first time. Many trips run the same
 * times at another hour, so such a trip profile is stored once, and each trip is its profile and its base. A difference
 * is coded in whole minutes where it is some, as nearly all are.
 * <p>
 * Blocks (bytes, of {@link VarInts}): the profiles' differences, arrival then departure per stop, each code plus one,
 * and 0 where the store has {@link TimetableStore#NO_LEG}, a profile having the stops of its first trip; each trip's
 * profile ({@link VarInts#newOrKnown}); each trip's base as the difference to the base before (none for a trip without
 * any time).
 */
final class BrowserTripTimes {

    // No real difference or time is this low
    private static final int NO_TIME = Integer.MIN_VALUE;
    private static final long NO_TIME_CODE = 0;

    /** Each event's arrival and departure seconds, as the store has them. */
    record Times(int[] evArrSec, int[] evDepSec) {}

    private BrowserTripTimes() {
    }

    /** The times of the store's trips firstTrip up to endTrip. */
    static void write(TimetableStore store, int firstTrip, int endTrip, BinaryBlocks.Writer out) throws IOException {
        Map<IntArrayKey, Integer> profiles = new HashMap<>();
        VarInts.Writer profileDifferences = new VarInts.Writer();
        int[] tripProfile = new int[endTrip - firstTrip];
        VarInts.Writer baseDifferences = new VarInts.Writer();
        int baseBefore = 0;
        for (int trip = firstTrip; trip < endTrip; trip++) {
            int firstEvent = store.firstEvent(trip);
            int stops = store.endEvent(trip) - firstEvent;
            int[] differences = new int[2 * stops];
            Arrays.fill(differences, NO_TIME);
            int base = NO_TIME;
            int previousSeconds = 0;
            for (int stop = 0; stop < stops; stop++) {
                int[] seconds = {store.arrivalSeconds(firstEvent + stop), store.departureSeconds(firstEvent + stop)};
                for (int side = 0; side < seconds.length; side++) {
                    if (seconds[side] == TimetableStore.NO_LEG) continue;
                    if (base == NO_TIME) {
                        base = seconds[side];
                        previousSeconds = base;
                    }
                    differences[2 * stop + side] = seconds[side] - previousSeconds;
                    previousSeconds = seconds[side];
                }
            }
            IntArrayKey key = new IntArrayKey(differences);
            Integer profile = profiles.get(key);
            if (profile == null) {
                profile = profiles.size();
                profiles.put(key, profile);
                for (int difference : differences) {
                    profileDifferences.add(difference == NO_TIME ? NO_TIME_CODE : code(difference) + 1);
                }
            }
            tripProfile[trip - firstTrip] = profile;
            if (base == NO_TIME) base = baseBefore;
            baseDifferences.add(code(base - baseBefore));
            baseBefore = base;
        }
        out.bytes(profileDifferences.toArray());
        out.bytes(VarInts.newOrKnown(tripProfile));
        out.bytes(baseDifferences.toArray());
    }

    /** The times of the trips whose events start at tripFirstEvent, as {@link #write} wrote them. */
    static Times read(BinaryBlocks.Reader in, int[] tripFirstEvent) throws IOException {
        VarInts.Reader profileDifferences = new VarInts.Reader(in.bytes());
        int[] tripProfile = VarInts.readNewOrKnown(in.bytes());
        VarInts.Reader baseDifferences = new VarInts.Reader(in.bytes());
        List<int[]> profiles = new ArrayList<>();
        int[] evArrSec = new int[tripFirstEvent[tripProfile.length]];
        int[] evDepSec = new int[evArrSec.length];
        int base = 0;
        for (int trip = 0; trip < tripProfile.length; trip++) {
            int firstEvent = tripFirstEvent[trip];
            if (tripProfile[trip] == profiles.size()) {
                int[] differences = new int[2 * (tripFirstEvent[trip + 1] - firstEvent)];
                for (int i = 0; i < differences.length; i++) {
                    long code = profileDifferences.next();
                    differences[i] = code == NO_TIME_CODE ? NO_TIME : difference(code - 1);
                }
                profiles.add(differences);
            }
            int[] differences = profiles.get(tripProfile[trip]);
            base += difference(baseDifferences.next());
            int previousSeconds = base;
            for (int event = firstEvent; event < tripFirstEvent[trip + 1]; event++) {
                int stop = event - firstEvent;
                evArrSec[event] = seconds(differences[2 * stop], previousSeconds);
                if (evArrSec[event] != TimetableStore.NO_LEG) previousSeconds = evArrSec[event];
                evDepSec[event] = seconds(differences[2 * stop + 1], previousSeconds);
                if (evDepSec[event] != TimetableStore.NO_LEG) previousSeconds = evDepSec[event];
            }
        }
        profileDifferences.checkAllRead();
        baseDifferences.checkAllRead();
        return new Times(evArrSec, evDepSec);
    }

    /** Whole minutes as an even number, seconds as an odd one. */
    private static long code(int seconds) {
        return seconds % GtfsTime.SECONDS_PER_MINUTE == 0
                ? VarInts.zigzag(seconds / GtfsTime.SECONDS_PER_MINUTE) << 1 : VarInts.zigzag(seconds) << 1 | 1;
    }

    private static int difference(long code) {
        int value = VarInts.unzigzag(code >>> 1);
        return (code & 1) == 0 ? value * GtfsTime.SECONDS_PER_MINUTE : value;
    }

    private static int seconds(int difference, int previousSeconds) {
        return difference == NO_TIME ? TimetableStore.NO_LEG : previousSeconds + difference;
    }
}
