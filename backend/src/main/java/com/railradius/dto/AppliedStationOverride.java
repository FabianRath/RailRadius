package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** A line of {@code station-overrides.txt} that the last load applied to a stop; part of {@link StationSanityReport}. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AppliedStationOverride {

    /** The canonical ID of the stop, as it was before any station merge. */
    private String stopId;
    private String name;
    /** "move", "hide", "checked", "merge", "english" or "clock". */
    private String action;
    /** The feed's position. */
    private double feedLatitude;
    private double feedLongitude;
    /** The position it was moved to; null but for "move". */
    private Double latitude;
    private Double longitude;
    /** The canonical ID of the station it was merged into; null but for "merge". */
    private String mergedInto;
    /** The {@code ## } heading the line stands under, which the admin panel folds its lines into; null for none. */
    private String group;
}
