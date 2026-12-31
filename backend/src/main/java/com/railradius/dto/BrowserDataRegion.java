package com.railradius.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** One region's browser data file (#258), in {@link BrowserDataInfo#getRegions()}. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BrowserDataRegion {

    private String region;
    private String version;
    private String path;
    private long sizeBytes;
    // West, south, east and north of the region's stations in degrees, so the page can tell which region a station or
    // view falls in; null for a region without coordinates
    private double[] bounds;
    // What turns an earlier version a browser kept into this one (#486); left out without any
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<BrowserDataUpdate> updates;
}
