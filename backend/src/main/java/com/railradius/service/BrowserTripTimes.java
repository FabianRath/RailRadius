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
 * profile, mostly one of those its stop sequence's trips ran last ({@link #profileCodes}); each trip's base as the difference to the base before (none for a trip without
 * any time).
 */
final class BrowserTripTimes {

    // No real difference or time is this low
    static final int NO_TIME = Integer.MIN_VALUE;
    static final long NO_TIME_CODE = 0;
    // How many of the last used profiles of each stop sequence a trip can name by their place
    static final int RECENT_PROFILES = 8;

    private BrowserTripTimes() {
    }

    /** The times of the store's trips from firstTrip on, one per trip's stop sequence in tripSequence. */
    static void write(TimetableStore store, int firstTrip, int[] tripSequence, BinaryBlocks.Writer out)
            throws IOException {
        Map<IntArrayKey, Integer> profiles = new HashMap<>();
        VarInts.Writer profileDifferences = new VarInts.Writer();
        int[] tripProfile = new int[tripSequence.length];
        VarInts.Writer baseDifferences = new VarInts.Writer();
        int baseBefore = 0;
        for (int trip = firstTrip; trip < firstTrip + tripSequence.length; trip++) {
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
        out.bytes(profileCodes(tripSequence, tripProfile));
        out.bytes(baseDifferences.toArray());
    }

    /**
     * Each trip's profile, profiles being numbered as first used: 0 for the next new one; 1 + i for the i-th of the
     * profiles its stop sequence's trips ran last, the last one first; else {@link #RECENT_PROFILES} + how far it is
     * below the next new one. Most sequences' trips run a few profiles in turn.
     */
    private static byte[] profileCodes(int[] tripSequence, int[] tripProfile) {
        VarInts.Writer codes = new VarInts.Writer();
        Map<Integer, List<Integer>> recent = new HashMap<>();
        int next = 0;
        for (int trip = 0; trip < tripProfile.length; trip++) {
            List<Integer> last = recent.computeIfAbsent(tripSequence[trip], sequence -> new ArrayList<>());
            Integer profile = tripProfile[trip];
            int place = last.indexOf(profile);
            if (profile == next) {
                codes.add(0);
                next++;
            } else {
                codes.add(place >= 0 ? 1 + place : RECENT_PROFILES + next - profile);
            }
            if (place >= 0) last.remove(place);
            last.addFirst(profile);
            if (last.size() > RECENT_PROFILES) last.removeLast();
        }
        return codes.toArray();
    }

    /** Whole minutes as an even number, seconds as an odd one. */
    private static long code(int seconds) {
        return seconds % GtfsTime.SECONDS_PER_MINUTE == 0
                ? VarInts.zigzag(seconds / GtfsTime.SECONDS_PER_MINUTE) << 1 : VarInts.zigzag(seconds) << 1 | 1;
    }
}
