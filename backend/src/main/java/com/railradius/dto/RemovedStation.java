package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A stop that only trips of a {@code not-rail.txt} rule served, so the last load left it out (#129); part of
 * {@link StationSanityReport}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RemovedStation {

    /** The canonical ID the stop would have had. */
    private String stopId;
    private String name;
    private double latitude;
    private double longitude;
    /** The rule's line, e.g. "germany;agency;Weissenburg". */
    private String rule;
    /** The {@code ## } heading the rule stands under, which the admin panel folds the stops into; null for none. */
    private String group;
}
