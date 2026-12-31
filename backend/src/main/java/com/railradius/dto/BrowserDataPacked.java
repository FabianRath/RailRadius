package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** A region's packed browser data file (#486), far smaller than its quick file and slower to unpack. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BrowserDataPacked {

    // As the file's path in BrowserDataRegion; its hash is the packed file's own, which the page checks
    private String path;
    private long sizeBytes;
}
