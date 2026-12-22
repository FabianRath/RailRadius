package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** How many rail trains a feed runs on an average day; part of {@link FeedStatus} and {@link FeedAlert}. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class TrainOutlook {

    /** In the busiest week from 120 days ago to four weeks ahead. */
    private int busiestWeek;
    /** In each of the next four weeks, the first starting today. */
    private List<Integer> nextWeeks;
}
