package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** What the last load from the zips fixed and flagged among the stops (#115); for the admin panel. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class StationSanityReport {

    /** When the load ran, ISO-8601; null if no load from the zips has been reported yet. */
    private String loadedAt;
    private List<AppliedStationOverride> overrides;
    /** Lines of {@code station-overrides.txt} that matched no stop, as source:raw stop ID. */
    private List<String> unusedOverrides;
    private List<FlaggedStation> flagged;
    /** Stops left out because only trips that {@code not-rail.txt} drops served them (#129). */
    private List<RemovedStation> removed;
}
