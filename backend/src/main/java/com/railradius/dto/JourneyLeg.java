package com.railradius.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class JourneyLeg {
    private String type;  // "TRAIN" or "TRANSFER"
    private String trainName;
    // Train number, direction and operator, for finding the train on the operator's site; null on TRANSFER legs
    private String trainNumber;
    private String headsign;
    private String operator;
    private String fromStation;
    private String toStation;
    // Canonical stop IDs as in ReachableStation.path, so the map can split the path into legs
    private String fromStopId;
    private String toStopId;
    private String fromCountry;
    private String toCountry;
    private String departureTime;
    private String arrivalTime;
    private String duration;
    private Integer durationMinutes;
    // TRAIN legs: the days this train leaves on, from today on (#186); null without calendar data
    private RunningDays runningDays;
    // TRAIN legs: true for the train that runs on none of the days on which all trains before it run
    private Boolean breaksCommonDay;
    // TRAIN legs: true if the train's days are estimated, not published per date (#259); left out otherwise
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean daysEstimated;
    // TRAIN legs of the network reach: true for a line without timetable (#297); left out otherwise
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean untimed;
    // TRAIN legs: where in ReachableStation.path the train is left, as it can pass that station before; left out on
    // TRANSFER legs
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer toPathIndex;
    // TRAIN legs, when the server has a track network (#110): per pair of consecutive stops its line along the
    // tracks as [lon, lat] points, null for a pair the tracks don't join. Null without a network
    private List<float[][]> track;
}
