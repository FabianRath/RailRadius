package com.railradius.service;

import com.railradius.util.GtfsTime;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Two trips of a day that go the same way at about the same time ({@link TrainCopies}), with the stations both stop at,
 * in their order. The other one's service day is dayShift days after the leading one's.
 */
record CopyPair(TrainCopy leading, TrainCopy other, int dayShift, List<Shared> shared) {

    /** A station both stop at, by the number of the stop in each. */
    record Shared(int leading, int other) {}

    private static final int NO_LEG = TimetableStore.NO_LEG;
    // A line's trains leave further apart than two feeds' times of one train, at least where nothing is changed
    private static final int SAME_TRAIN_SECONDS = 10 * GtfsTime.SECONDS_PER_MINUTE;
    private static final int MAX_SECONDS_OFF = 90 * GtfsTime.SECONDS_PER_MINUTE;
    private static final int MIN_SHARED_STATIONS = 2;

    /** Empty if the two have no day in common, don't go the same way or are further apart than one train can be. */
    static Optional<CopyPair> of(TrainCopy leading, TrainCopy other, int dayShift) {
        ServiceDays days = leading.trip().days();
        ServiceDays otherDays = other.trip().days();
        boolean onlyOneHasDates = (days == ServiceDays.EVERY_DAY) != (otherDays == ServiceDays.EVERY_DAY);
        if (onlyOneHasDates || days.intersect(otherDays, dayShift).isEmpty()
                || DataQuality.group(leading.trip().qualityBits()) != DataQuality.group(other.trip().qualityBits())) {
            return Optional.empty();
        }
        CopyPair pair = new CopyPair(leading, other, dayShift, new ArrayList<>());
        int leastOff = Integer.MAX_VALUE;
        int lastOther = -1;
        for (int stop = 0; stop < leading.trip().stopCount(); stop++) {
            Integer otherStop = other.stopByStation().get(leading.trip().station(stop));
            if (otherStop == null) continue;
            int off = pair.secondsOff(stop, otherStop);
            if (otherStop < lastOther || off > MAX_SECONDS_OFF) return Optional.empty();
            lastOther = otherStop;
            leastOff = Math.min(leastOff, off);
            pair.shared.add(new Shared(stop, otherStop));
        }
        return pair.shared.size() < MIN_SHARED_STATIONS || leastOff > SAME_TRAIN_SECONDS
                ? Optional.empty() : Optional.of(pair);
    }

    /** By how much the two differ at a stop, in leaving it or, where one of them ends, in arriving. */
    private int secondsOff(int stop, int otherStop) {
        if (leading.hasLegFrom(stop) && other.hasLegFrom(otherStop)) {
            return Math.abs(leading.departure(stop) - otherDeparture(otherStop));
        }
        if (stop > 0 && otherStop > 0) return Math.abs(leading.arrival(stop) - otherArrival(otherStop));
        // One ends where the other begins
        return Integer.MAX_VALUE;
    }

    /** The days of the leading one on which both run. */
    ServiceDays days() {
        return leading.trip().days().intersect(other.trip().days(), dayShift);
    }

    /** On the clock of the leading one's day. */
    int otherArrival(int stop) {
        return moved(other.arrival(stop));
    }

    /** On the clock of the leading one's day. */
    int otherDeparture(int stop) {
        return moved(other.departure(stop));
    }

    private int moved(int seconds) {
        return seconds == NO_LEG ? NO_LEG : seconds + dayShift * GtfsTime.SECONDS_PER_DAY;
    }

    /** Whether the other one is a part of the leading one, which goes there then and allows passengers as much. */
    boolean isOtherPart(int maxSecondsOff) {
        return shared.size() == other.trip().stopCount() && shared.stream().allMatch(stop ->
                isAsIn(stop, maxSecondsOff, other, stop.other(), leading, stop.leading()));
    }

    /** As {@link #isOtherPart}, the other way round. */
    boolean isLeadingPart(int maxSecondsOff) {
        return shared.size() == leading.trip().stopCount() && shared.stream().allMatch(stop ->
                isAsIn(stop, maxSecondsOff, leading, stop.leading(), other, stop.other()));
    }

    private boolean isAsIn(Shared stop, int maxSecondsOff, TrainCopy part, int partStop, TrainCopy whole,
                           int wholeStop) {
        boolean sameArrival = partStop == 0
                || Math.abs(leading.arrival(stop.leading()) - otherArrival(stop.other())) <= maxSecondsOff;
        boolean sameDeparture = !part.hasLegFrom(partStop)
                || Math.abs(leading.departure(stop.leading()) - otherDeparture(stop.other())) <= maxSecondsOff;
        // Nobody leaves where the part begins or boards where it ends
        int needed = (partStop == 0 ? 0 : StopAccess.NO_ALIGHTING)
                | (part.hasLegFrom(partStop) ? StopAccess.NO_BOARDING : 0);
        return sameArrival && sameDeparture
                && (whole.trip().access(wholeStop) & ~part.trip().access(partStop) & needed) == 0;
    }
}
