package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** An update of a region's browser data file (#486): from the version a browser kept, to the region's. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BrowserDataUpdate {

    // The region's version the update starts from
    private String from;
    // Ends in the update file's own hash, which the page checks
    private String path;
    private long sizeBytes;
}
