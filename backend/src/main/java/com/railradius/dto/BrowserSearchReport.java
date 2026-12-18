package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** A search a browser ran (#12), with the parameters the server's stream would have had (#268). */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BrowserSearchReport {
    private String stationId;
    private int maxTransfers;
    private Integer minTransferMinutes;
    private Integer maxTransferMinutes;
    private Double maxJourneyHours;
    // live or theoretical (#280); null for live
    private String mode;
    // 4w or all (#274); null for 4w
    private String horizon;
}
