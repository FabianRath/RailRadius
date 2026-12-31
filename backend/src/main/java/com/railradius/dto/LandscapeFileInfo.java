package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** One file of the landscape (#464): its version, the path to get it from and its gzipped size. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LandscapeFileInfo {
    private String version;
    private String path;
    private long sizeBytes;
}
