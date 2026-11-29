package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** The search stream's error event: why the search failed, for the page to say in its own language (#185). */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SearchError {
    // A SearchRefusal.Reason, or FAILED for anything else
    private String reason;
    // The same in English, for a client that doesn't know the reason
    private String message;
    // TOO_MANY_SEARCHES only: when the budget allows the search, else null
    private Long waitSeconds;
}
