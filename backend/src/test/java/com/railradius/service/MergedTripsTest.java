package com.railradius.service;

import com.railradius.model.Connection;
import com.railradius.model.Station;
import com.railradius.service.MergedTrips.Trip;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Trips of the same stations and times: phi's and chi's numbers join the parts of a cut train, psi's do not. */
class MergedTripsTest {

    private final TestNetwork network = new TestNetwork();

    // psi's number is its own, so its copy of the train must not stay behind beside the joined one
    @Test
    void aCopyFromAFeedWhoseNumbersNameNoTrainIsPartOfTheJoinedTrain() {
        trip("phi:1", "100", "x:A", "x:B", 3600);
        trip("psi:1", "200", "x:A", "x:B", 3600);
        trip("chi:1", "100", "x:B", "x:C", 7200);

        assertThat(merged()).containsExactly("phi:1+chi:1");
    }

    // Else the train's next part, found by its number, would go on from a trip that has none
    @Test
    void theTripWithANumberStandsForOneAlikeWithout() {
        trip("phi:1", null, "x:A", "x:B", 3600);
        trip("phi:2", "200", "x:A", "x:B", 3600);
        trip("chi:1", "200", "x:B", "x:C", 7200);

        assertThat(merged()).containsExactly("phi:2+chi:1");
    }

    @Test
    void anInSeatTransferGoesToTheTrainItNamesAmongThoseAlike() {
        trip("phi:1", "100", "x:A", "x:B", 3600);
        trip("phi:2", "200", "x:A", "x:B", 3600);
        trip("chi:1", "300", "x:B", "x:C", 7200);
        network.built().addSeatTransfers(List.of(new SeatTransfers.Pair("phi:2", "chi:1")));

        assertThat(merged()).containsExactlyInAnyOrder("phi:1", "phi:2+chi:1");
    }

    private List<String> merged() {
        return MergedTrips.of(network.built(), 0).trips().stream().map(Trip::tripId).toList();
    }

    /** One leg of 1,800 s between two of the stations A, B and C, west to east. */
    private void trip(String tripId, String number, String from, String to, int departureSeconds) {
        for (String id : List.of(from, to)) {
            network.addStationIfAbsent(Station.builder().id(id).name(id).latitude(0.0)
                    .longitude((double) (id.charAt(2) - 'A')).build());
        }
        network.addTrip(tripId, List.of(from, to), new TripInfo(number, null, null), null, DataQuality.EXACT);
        network.addConnection(Connection.builder().tripId(tripId).routeName("R").fromStopId(from).toStopId(to)
                .departureTimeSeconds(departureSeconds).arrivalTimeSeconds(departureSeconds + 1800).build());
    }
}
