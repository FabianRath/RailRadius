package com.railradius.controller;

import com.railradius.dto.FeedAlertMailResult;
import com.railradius.dto.FeedAlertStatus;
import com.railradius.dto.FeedDownloadResult;
import com.railradius.dto.FeedStatus;
import com.railradius.dto.FeedStorage;
import com.railradius.service.FeedAlerts;
import com.railradius.service.FeedUpdateCenter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** The admin's feed downloads and feed alerts, under {@code /api/admin/feeds}. */
@RestController
@RequestMapping("/api/admin/feeds")
@RequiredArgsConstructor
public class AdminFeedController {

    private final FeedUpdateCenter feedUpdateCenter;
    private final FeedAlerts feedAlerts;

    /** Every GTFS zip with the days its timetable covers. */
    @GetMapping
    public List<FeedStatus> getFeeds() {
        return feedUpdateCenter.statuses();
    }

    /** Disk space of the zips in use and of the replaced ones kept in previous/. */
    @GetMapping("/storage")
    public FeedStorage getFeedStorage() {
        return feedUpdateCenter.storage();
    }

    /** Downloads a new version of one feed (minutes for the big ones); 404 if it has no download URL. */
    @PostMapping("/{source}/download")
    public ResponseEntity<FeedDownloadResult> downloadFeed(@PathVariable String source) {
        return feedUpdateCenter.download(source)
                .map(result -> ResponseEntity.status(statusOf(result)).body(result))
                .orElse(ResponseEntity.notFound().build());
    }

    /** Downloads every missing, expired, thinned-out or expiring feed that has a download URL. */
    @PostMapping("/download-outdated")
    public List<FeedDownloadResult> downloadOutdatedFeeds() {
        return feedUpdateCenter.downloadOutdated();
    }

    /** The daily alert mail about served feeds that end soon: on or off, and the feeds due, paused or not. */
    @GetMapping("/alerts")
    public FeedAlertStatus getFeedAlerts() {
        return feedAlerts.status();
    }

    @PutMapping("/alerts")
    public FeedAlertStatus setFeedAlerts(@RequestParam("enabled") boolean enabled) {
        return feedAlerts.setEnabled(enabled);
    }

    /** Mails the current alert now, also while alerts are off, to check the mail setup. */
    @PostMapping("/alerts/test")
    public FeedAlertMailResult sendTestFeedAlert() {
        return feedAlerts.sendTest();
    }

    /** Leaves a served feed out of the alert mail until its data changes; 404 if it is not served. */
    @PutMapping("/{source}/alert-pause")
    public ResponseEntity<FeedAlertStatus> pauseFeedAlert(@PathVariable String source) {
        return ResponseEntity.of(feedAlerts.pause(source));
    }

    @DeleteMapping("/{source}/alert-pause")
    public FeedAlertStatus resumeFeedAlert(@PathVariable String source) {
        return feedAlerts.resume(source);
    }

    private static HttpStatus statusOf(FeedDownloadResult result) {
        return result.getOutcome() == FeedDownloadResult.Outcome.BUSY ? HttpStatus.CONFLICT : HttpStatus.OK;
    }
}
