package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Which stations a stream's numbers mean: the region's in this version of the names files. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class NumberTable {

    private String version;
    private String region;
    // West, south, east, north: where the packed places start from
    private double[] bounds;
}
