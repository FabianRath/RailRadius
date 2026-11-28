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

    /** The canonical ID of the stop, as it was before any station merge. */
    private String stopId;
    private String name;
    private double latitude;
    private double longitude;
    /** The rule's name: "speed", "range" or "country". */
    private String rule;
    /** What the rule saw, e.g. the implied speed and the neighbouring stop. */
    private String evidence;
}
