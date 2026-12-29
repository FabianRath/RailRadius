package com.railradius.model;

import com.railradius.util.GtfsTime;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** A leg of a trip as {@code TestNetwork} takes it. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Connection {
    private String tripId;
    private String routeName;
    private String fromStopId;
    private String toStopId;
    // Seconds since midnight
    private int departureTimeSeconds;
    private int arrivalTimeSeconds;

    public String getDepartureTime() {
        return GtfsTime.format(departureTimeSeconds);
    }

    public String getArrivalTime() {
        return GtfsTime.format(arrivalTimeSeconds);
    }
}
