package com.railradius.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** A region's packed browser data file (#486), far smaller than its quick file and slower to unpack. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BrowserDataPacked {

    // As the file's path in BrowserDataRegion; its hash is the packed file's own, which the page checks
    private String path;
    private long sizeBytes;
    // What turns an earlier version a browser kept into this one (#486); left out without any
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<BrowserDataUpdate> updates;
}
