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
public class ReachableStation {
    private String stopId;
    private String stopName;
    private String country;
    private Double latitude;
    private Double longitude;
    private Integer transfers;
    private String totalDuration;
    private Integer totalDurationMinutes;
    private List<String> path;
    private List<String> pathNames;
    // The path's stations by number, -1 for one without; only for a journey asked for by number
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<Integer> pathNumbers;
    private List<JourneyLeg> legs;
    // When every train of the journey runs; null without calendar data or without a common day
    private RunningDays runningDays;
    // False if the trains share no date (B33); the search compares their exact days (#274), so a safeguard only
    private Boolean hasCommonDay;
    // Name of a station the journey passes twice, or null: a round trip that bridges a wait longer than the limit (F24)
    private String roundTripStation;
}
