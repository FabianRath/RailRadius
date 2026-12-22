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
    private String totalDuration;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer totalDurationMinutes;
    // True if the path shown has a train with estimated days (#259); left out otherwise, so Europe's stream stays as
    // it was
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean estimatedOnly;
    // True if the path shown rides a line without timetable (#297), only in the network reach; left out otherwise
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean untimed;
}
