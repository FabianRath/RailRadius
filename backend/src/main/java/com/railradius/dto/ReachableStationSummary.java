package com.railradius.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A reachable station as the stream sends it: enough to draw it on the map. Its journey (path, legs, running days)
 * is fetched when the station is clicked, as a {@link ReachableStation}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ReachableStationSummary {
    private String stopId;
    private String stopName;
    private String country;
    private Double latitude;
    private Double longitude;
    private Integer transfers;
    // Left out in the network reach (#281), which has no times; always there in the other modes
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer totalDurationMinutes;
    // True if the path shown has a train with estimated days (#259); left out otherwise, so Europe's stream stays as
    // it was
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean estimatedOnly;
    // How often the station can be reached like this (#421): on how many of the 4 weeks from today there is a journey
    // with as many changes, at most a quarter slower than the fastest or 30 min if that is more, and how many departures
    // those days have together. Left out over the whole timetable and in the network reach
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer days;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer departures;
    // Of how many days from today on, if a timetable ends within the 4 weeks and only its days are counted; left out
    // for all 28
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer coveredDays;
    // True if the path shown rides a line without timetable (#297), only in the network reach; left out otherwise
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean untimed;
}
