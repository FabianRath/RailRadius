package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** A stop that a station sanity rule flagged as likely wrong; part of {@link StationSanityReport}. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FlaggedStation {

    /** The canonical ID and name of the stop as its feed has it, before any station merge. */
    private String stopId;
    private String name;
    private double latitude;
    private double longitude;
    /** The rule's name: "speed", "range" or "country". */
    private String rule;
    /** What the rule saw, e.g. the implied speed and the neighbouring stop. */
    private String evidence;
    /** The served station the stop is part of after the station merge, its name as shown everywhere else. */
    private String stationId;
    private String stationName;
}
