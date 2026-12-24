package com.railradius.service;

import com.railradius.dto.TrainOutlook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Finds feeds whose trains have almost all run out though a few still run, or a single leftover date lies ahead
 * (#365). A feed has thinned out when one of the coming weeks has at most a set share of the trains of its busiest
 * week. Only whole weeks before the feed's last day count: a feed that simply ends soon is expiring instead.
 */
@Component
public class ThinningCheck {

    private static final int DAYS_PER_WEEK = 7;
    private static final int WEEKS_AHEAD = 4;
    // A season back, so a summer timetable is not held against the winter's
    private static final int DAYS_BACK = 120;

    private final double maxShare;

    public ThinningCheck(@Value("${railradius.feeds.thinned-out-share:0.35}") double maxShare) {
        this.maxShare = maxShare;
    }

    boolean isThinnedOut(FeedTimespan feed, LocalDate today) {
        return isThinnedOut(feed, feed, today);
    }

    /** Whether {@code download} has so few trains in one of the weeks ahead that the feed counts as thinned out. */
    private boolean isThinnedOut(FeedTimespan download, FeedTimespan current, LocalDate today) {
        return !download.trainsPerDay().isEmpty()
                && wholeWeeksAhead(download, today).anyMatch(isThinAgainst(download, current, today));
    }

    /** Whether {@code download} has hardly any trains, against {@code current}'s busiest week, in every week ahead. */
    boolean isThinnedOutThroughout(FeedTimespan download, FeedTimespan current, LocalDate today) {
        List<LocalDate> weeks = wholeWeeksAhead(download, today).toList();
        return !download.trainsPerDay().isEmpty() && !weeks.isEmpty()
                && weeks.stream().allMatch(isThinAgainst(download, current, today));
    }

    private Predicate<LocalDate> isThinAgainst(FeedTimespan download, FeedTimespan current, LocalDate today) {
        double limit = busiestWeek(current, today) * maxShare;
        return start -> download.trains(start, DAYS_PER_WEEK) <= limit;
    }

    private static Stream<LocalDate> wholeWeeksAhead(FeedTimespan feed, LocalDate today) {
        return IntStream.range(0, WEEKS_AHEAD)
                .mapToObj(week -> today.plusWeeks(week))
                .filter(start -> !start.plusDays(DAYS_PER_WEEK - 1).isAfter(feed.validity().lastDay()));
    }

    TrainOutlook outlook(FeedTimespan feed, LocalDate today) {
        return TrainOutlook.builder()
                .busiestWeek(perDay(busiestWeek(feed, today)))
                .nextWeeks(IntStream.range(0, WEEKS_AHEAD)
                        .mapToObj(week -> perDay(feed.trains(today.plusWeeks(week), DAYS_PER_WEEK)))
                        .toList())
                .build();
    }

    /** The coming weeks count too: a new zip may start today. */
    private static int busiestWeek(FeedTimespan feed, LocalDate today) {
        return IntStream.rangeClosed(-DAYS_BACK, (WEEKS_AHEAD - 1) * DAYS_PER_WEEK)
                .map(day -> feed.trains(today.plusDays(day), DAYS_PER_WEEK))
                .max().orElseThrow();
    }

    private static int perDay(int trainsPerWeek) {
        return Math.toIntExact(Math.round((double) trainsPerWeek / DAYS_PER_WEEK));
    }
}
