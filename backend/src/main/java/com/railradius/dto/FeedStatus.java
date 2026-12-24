package com.railradius.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** One GTFS zip in the feed directory (or an expected one without a zip) and how long its timetable runs; returned by {@code GET /api/admin/feeds}. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FeedStatus {

    /**
     * Declared in the order the admin panel lists feeds: the ones that need action first. {@code MISSING}: an
     * expected feed (see {@code railradius.feeds.sources}) has no zip yet. {@code THINNED_OUT}: it still runs, but
     * one of the coming weeks has hardly any trains against its busiest one (#365).
     */
    public enum State { MISSING, EXPIRED, THINNED_OUT, NOT_YET_VALID, NO_CALENDAR, UNREADABLE, EXPIRING, OK }

    private String source;
    private String fileName;
    private long sizeBytes;
    /** Last modification of the zip, i.e. when it was downloaded. */
    private Instant downloadedAt;
    /** First and last day any service of the feed runs; null without a calendar. */
    private LocalDate firstServiceDate;
    private LocalDate lastServiceDate;
    /** Days from today to {@code lastServiceDate}, negative once expired; null without a calendar. */
    private Long daysLeft;
    /**
     * Rail operators with at least 5 % of the feed's rail trips whose last train runs before {@code lastServiceDate},
     * earliest first. The first one decides {@link State#EXPIRING}, as its trains are gone before the calendar ends.
     */
    private List<OperatorEnd> earlyEndingOperators;
    /** Null without a calendar. */
    private TrainOutlook trainsPerDay;
    private State state;
    /** From {@code gtfs-feeds.txt}; null for feeds that are downloaded by hand. */
    private String downloadUrl;
    /** Last day on which the feed is not downloaded, and why, from {@code gtfs-feeds.txt}; null when not on hold. */
    private LocalDate heldUntil;
    private String holdReason;
}
