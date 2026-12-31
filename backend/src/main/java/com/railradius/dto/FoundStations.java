package com.railradius.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Stations a search found with the same number of changes, as the stream sends them: by ID only if the page has their
 * names and places from {@code /api/station-labels}, else whole.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class FoundStations {
    @JsonInclude
    private int transfers;
    private List<String> ids;
    // One per ID; left out in the network reach (#281), which has no times
    private List<Integer> minutes;
    // One per ID, as in ReachableStationSummary (#421): left out over the whole timetable and in the network reach, the
    // covered days also when they are all 28 for each
    private List<Integer> days;
    private List<Integer> departures;
    private List<Integer> coveredDays;
    // Places in ids: paths that have a train with estimated days (#259), and that ride a line without timetable (#297)
    private List<Integer> estimated;
    private List<Integer> untimed;
    // For a page that asks for numbers, in place of ids and the lists beside it: NumberedAnswer in base64, and with a
    // search's first ones what they are numbers of
    private String packed;
    private NumberTable table;
    // Whole: those the page's labels don't have, all of them for a page without labels
    private List<ReachableStationSummary> others;
}
