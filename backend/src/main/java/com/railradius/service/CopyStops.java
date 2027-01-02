package com.railradius.service;

import com.railradius.service.CopyPair.Shared;
import com.railradius.util.GtfsTime;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** The stops of the train that two copies are, each with what the feed says that is to be believed there. */
record CopyStops(CopyPair pair, FeedClaims claims) {

    /** A stop on the clock of the leading copy's day. */
    record Call(int station, int arrival, int departure, byte access) {}

    private static final int NO_LEG = TimetableStore.NO_LEG;
    // Feeds round differently, so between two stations timed by two feeds a train can seem this much faster
    private static final int ROUNDING_SECONDS = 3 * GtfsTime.SECONDS_PER_MINUTE;

    /** The stops of the train the two are, empty if they part at an end or their times don't fit together. */
    Optional<List<Call>> calls() {
        Shared first = pair.shared().getFirst();
        Shared last = pair.shared().getLast();
        Optional<List<Call>> before = outside(IntStream.range(0, first.leading()),
                IntStream.range(0, first.other()));
        Optional<List<Call>> after = outside(
                IntStream.range(last.leading() + 1, pair.leading().trip().stopCount()),
                IntStream.range(last.other() + 1, pair.other().trip().stopCount()));
        if (before.isEmpty() || after.isEmpty()) return Optional.empty();
        List<Predicate<Shared>> leadingTells = List.of(shared -> !isOthersToTell(shared), shared -> true);
        return leadingTells.stream()
                .map(tells -> Stream.of(before.get(), within(tells), after.get()).flatMap(List::stream).toList())
                .filter(this::fits).findFirst();
    }

    /**
     * The stops before the first shared one, or after the last: of the copy that goes further, whoever is at home
     * there, unless the leading one's feed knows where its trains end; if both do, of the one whose stops the other's
     * feed needn't know. Empty if that is both or neither.
     */
    private Optional<List<Call>> outside(IntStream leadingStops, IntStream otherStops) {
        List<Call> leading = leadingStops.mapToObj(this::leadingCall).toList();
        List<Call> other = otherStops.mapToObj(this::otherCall).toList();
        if (leading.isEmpty()) return Optional.of(claims.knowWholeTrain(pair.leading().sources()) ? List.of() : other);
        if (other.isEmpty()) return Optional.of(leading);
        boolean leadingHolds = leading.stream().anyMatch(call -> holdsAlone(pair.leading(), pair.other(), call));
        boolean otherHolds = other.stream().anyMatch(call -> holdsAlone(pair.other(), pair.leading(), call));
        return leadingHolds == otherHolds ? Optional.empty() : Optional.of(leadingHolds ? leading : other);
    }

    /** Whether a stop that only one copy has can be right: not if only the other's feed is at home there. */
    private boolean holdsAlone(TrainCopy copy, TrainCopy lacking, Call call) {
        return !claims.isAtHome(lacking.sources(), call.station()) || claims.isAtHome(copy.sources(), call.station());
    }

    private boolean isOthersToTell(Shared shared) {
        int station = pair.leading().trip().station(shared.leading());
        return !claims.isAtHome(pair.leading().sources(), station) && claims.isAtHome(pair.other().sources(), station);
    }

    /** The stops from the first shared one to the last. */
    private List<Call> within(Predicate<Shared> leadingTells) {
        List<Call> calls = new ArrayList<>();
        Shared before = null;
        for (Shared shared : pair.shared()) {
            if (before != null) calls.addAll(between(before, shared));
            calls.add(sharedCall(shared, leadingTells.test(shared)));
            before = shared;
        }
        return calls;
    }

    /**
     * The stops between two shared ones that follow each other. One the other's feed should know can still be right
     * where both have the same times and that feed has no other stop instead: it just leaves it out.
     */
    private List<Call> between(Shared from, Shared to) {
        List<Call> leading = IntStream.range(from.leading() + 1, to.leading()).mapToObj(this::leadingCall).toList();
        List<Call> other = IntStream.range(from.other() + 1, to.other()).mapToObj(this::otherCall).toList();
        boolean isLeftOut = (leading.isEmpty() || other.isEmpty()) && isSameRide(from, to);
        return Stream.concat(
                leading.stream().filter(call -> isLeftOut || holdsAlone(pair.leading(), pair.other(), call)),
                other.stream().filter(call -> isLeftOut || holdsAlone(pair.other(), pair.leading(), call)))
                .sorted(Comparator.comparingInt(Call::arrival)).toList();
    }

    private boolean isSameRide(Shared from, Shared to) {
        int departureOff = pair.leading().departure(from.leading()) - pair.otherDeparture(from.other());
        int arrivalOff = pair.leading().arrival(to.leading()) - pair.otherArrival(to.other());
        return Math.abs(departureOff) <= ROUNDING_SECONDS && Math.abs(arrivalOff) <= ROUNDING_SECONDS;
    }

    private Call leadingCall(int stop) {
        TrainCopy leading = pair.leading();
        return new Call(leading.trip().station(stop), leading.arrival(stop), leading.departure(stop),
                leading.trip().access(stop));
    }

    private Call otherCall(int stop) {
        return new Call(pair.other().trip().station(stop), pair.otherArrival(stop), pair.otherDeparture(stop),
                pair.other().trip().access(stop));
    }

    /** Where the copy that tells the times begins or ends and the other goes through, that one tells the rest. */
    private Call sharedCall(Shared shared, boolean leadingTells) {
        Call leading = leadingCall(shared.leading());
        Call other = otherCall(shared.other());
        Call told = leadingTells ? leading : other;
        Call rest = leadingTells ? other : leading;
        int arrival = told.arrival();
        int departure = told.departure();
        byte access = told.access();
        if (arrival == NO_LEG && rest.arrival() != NO_LEG) {
            arrival = Math.min(rest.arrival(), departure);
            access &= rest.access();
        }
        if (departure == NO_LEG && rest.departure() != NO_LEG) {
            departure = Math.max(rest.departure(), arrival);
            access &= rest.access();
        }
        return new Call(told.station(), arrival, departure, access);
    }

    /** Whether time never runs back, and no ride is faster than in both copies. */
    private boolean fits(List<Call> calls) {
        for (int i = 1; i < calls.size(); i++) {
            Call from = calls.get(i - 1);
            Call to = calls.get(i);
            int ride = to.arrival() - from.departure();
            if (ride < 0 || to.departure() != NO_LEG && to.departure() < to.arrival()) return false;
            int known = IntStream.of(pair.leading().ride(from.station(), to.station()),
                    pair.other().ride(from.station(), to.station())).filter(seconds -> seconds != NO_LEG).min()
                    .orElse(ride);
            if (ride < known - ROUNDING_SECONDS) return false;
        }
        return true;
    }
}
