package com.railradius.service;

import com.railradius.dto.FeedAlert;
import com.railradius.dto.FeedAlertMailResult;
import com.railradius.dto.FeedAlertStatus;
import com.railradius.dto.OperatorEnd;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * One mail a day about the served feeds whose trains end within {@code railradius.feeds.alerts.days} (F29) or have
 * thinned out (#365). It reads the served data ({@link TransitGraph#feedTimespans}), not the zips, so it works on a
 * server without them. Whether
 * alerts are on and which feeds are paused is kept in a small JSON file, so both survive a restart. A pause holds
 * until the feed's trains end on another day, i.e. until new data for it is served.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class FeedAlerts {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final TransitGraph graph;
    private final ThinningCheck thinningCheck;
    // Only there when spring.mail.host is set
    private final Optional<JavaMailSender> mailSender;

    @Value("${railradius.feeds.alerts.days:14}")
    private int alertDays;

    @Value("${railradius.feeds.alerts.to:}")
    private String recipient;

    @Value("${railradius.feeds.alerts.from:}")
    private String sender;

    @Value("${railradius.feeds.alerts.settings-file:data/feed-alerts.json}")
    private String settingsFile;

    // Changes hold the lock; reads don't, as a mail may take as long as the mail server's timeouts
    private volatile Settings settings = Settings.OFF;

    /** paused: source -> the day its trains ended when it was paused. */
    record Settings(boolean enabled, Map<String, LocalDate> paused) {
        static final Settings OFF = new Settings(false, Map.of());

        Settings {
            paused = paused == null ? Map.of() : Map.copyOf(paused);
        }
    }

    @PostConstruct
    synchronized void loadSettings() {
        Path file = settingsPath();
        if (!Files.exists(file)) return;
        try {
            // A file that holds only "null" reads as no settings at all
            settings = Objects.requireNonNullElse(JSON.readValue(file.toFile(), Settings.class), Settings.OFF);
        } catch (JacksonException e) {
            log.warn("Feed alert settings {} not readable; alerts are off", file, e);
        }
    }

    public FeedAlertStatus status() {
        return status(LocalDate.now());
    }

    FeedAlertStatus status(LocalDate today) {
        return FeedAlertStatus.builder()
                .enabled(settings.enabled())
                .mailConfigured(mailConfigured())
                .recipient(recipient.isBlank() ? null : recipient)
                .alertDays(alertDays)
                .feeds(due(today))
                .build();
    }

    public synchronized FeedAlertStatus setEnabled(boolean enabled) {
        save(new Settings(enabled, settings.paused()));
        log.info("Feed alert mail turned {}", enabled ? "on" : "off");
        return status();
    }

    /** Leaves the feed out of the alert mail until its trains end on another day. Empty if it is not served. */
    public synchronized Optional<FeedAlertStatus> pause(String source) {
        Optional<FeedTimespan> feed = graph.feedTimespans().stream()
                .filter(timespan -> timespan.source().equals(source))
                .findFirst();
        feed.ifPresent(timespan -> {
            Map<String, LocalDate> paused = new TreeMap<>(settings.paused());
            paused.put(source, timespan.trainsEnd());
            save(new Settings(settings.enabled(), paused));
        });
        return feed.map(timespan -> status());
    }

    public synchronized FeedAlertStatus resume(String source) {
        Map<String, LocalDate> paused = new TreeMap<>(settings.paused());
        paused.remove(source);
        save(new Settings(settings.enabled(), paused));
        return status();
    }

    @Scheduled(cron = "${railradius.feeds.alerts.cron:0 0 8 * * *}")
    public void sendDailyAlert() {
        sendDailyAlert(LocalDate.now());
    }

    void sendDailyAlert(LocalDate today) {
        if (!settings.enabled()) return;
        List<FeedAlert> feeds = unpaused(today);
        if (feeds.isEmpty()) {
            log.info("Feed alert: no unpaused feed ends within {} days or has thinned out", alertDays);
            return;
        }
        FeedAlertMailResult result = send(feeds);
        if (!result.isSent()) log.warn("Feed alert not mailed: {}", result.getMessage());
    }

    /** Mails what the daily alert would, now and whether alerts are on or off, so the mail setup can be checked. */
    public FeedAlertMailResult sendTest() {
        return sendTest(LocalDate.now());
    }

    FeedAlertMailResult sendTest(LocalDate today) {
        return send(unpaused(today));
    }

    private List<FeedAlert> due(LocalDate today) {
        LocalDate limit = today.plusDays(alertDays);
        return graph.feedTimespans().stream()
                .map(timespan -> alert(timespan, today))
                .filter(alert -> alert.isThinnedOut() || !alert.getTrainsEnd().isAfter(limit))
                .sorted(Comparator.comparing(FeedAlert::getTrainsEnd).thenComparing(FeedAlert::getSource))
                .toList();
    }

    private FeedAlert alert(FeedTimespan timespan, LocalDate today) {
        LocalDate trainsEnd = timespan.trainsEnd();
        return FeedAlert.builder()
                .source(timespan.source())
                .lastServiceDate(timespan.validity().lastDay())
                .trainsEnd(trainsEnd)
                .daysLeft(ChronoUnit.DAYS.between(today, trainsEnd))
                .earlyEndingOperators(timespan.earlyEndingOperators())
                .trainsPerDay(ThinningCheck.outlook(timespan, today))
                .thinnedOut(thinningCheck.isThinnedOut(timespan, today))
                .paused(trainsEnd.equals(settings.paused().get(timespan.source())))
                .build();
    }

    private List<FeedAlert> unpaused(LocalDate today) {
        return due(today).stream().filter(alert -> !alert.isPaused()).toList();
    }

    private FeedAlertMailResult send(List<FeedAlert> feeds) {
        if (!mailConfigured()) {
            return new FeedAlertMailResult(false,
                    "Mail is not configured: set spring.mail.host and railradius.feeds.alerts.to");
        }
        SimpleMailMessage message = new SimpleMailMessage();
        if (!sender.isBlank()) message.setFrom(sender);
        message.setTo(recipient);
        message.setSubject(feeds.isEmpty()
                ? String.format("RailRadius: no feed ends within %d days or has thinned out", alertDays)
                : String.format("RailRadius: %d feed(s) end within %d days or have thinned out", feeds.size(),
                        alertDays));
        message.setText(text(feeds));
        try {
            mailSender.orElseThrow().send(message);
        } catch (MailException e) {
            log.warn("Feed alert mail to {} failed", recipient, e);
            return new FeedAlertMailResult(false, "Sending failed: " + e.getMessage());
        }
        log.info("Feed alert mailed to {}: {} feed(s)", recipient, feeds.size());
        return new FeedAlertMailResult(true, "Sent to " + recipient);
    }

    private String text(List<FeedAlert> feeds) {
        if (feeds.isEmpty()) {
            return String.format("No served feed, apart from paused ones, ends within %d days or has thinned out.%n",
                    alertDays);
        }
        String lines = feeds.stream().map(FeedAlerts::line).collect(Collectors.joining(System.lineSeparator()));
        return String.format("These served feeds end within %d days or have hardly any trains left:%n%n%s%n%n"
                + "Download new data, rebuild the store and upload it, or pause a feed in the admin panel "
                + "(Alerts tab).%n", alertDays, lines);
    }

    private static String line(FeedAlert alert) {
        long days = alert.getDaysLeft();
        String when = days < 0
                ? String.format("trains ended %s (%d days ago)", alert.getTrainsEnd(), -days)
                : String.format("trains end %s (in %d days)", alert.getTrainsEnd(), days);
        if (alert.isThinnedOut()) {
            when += String.format("; only %s trains a day in the next weeks, %d in the busiest",
                    alert.getTrainsPerDay().getNextWeeks().stream().map(String::valueOf)
                            .collect(Collectors.joining(", ")),
                    alert.getTrainsPerDay().getBusiestWeek());
        }
        if (alert.getEarlyEndingOperators().isEmpty()) return String.format("- %s: %s", alert.getSource(), when);
        String operators = alert.getEarlyEndingOperators().stream()
                .map(OperatorEnd::getOperator)
                .collect(Collectors.joining(", "));
        return String.format("- %s: %s; ending early: %s, the feed runs until %s", alert.getSource(), when,
                operators, alert.getLastServiceDate());
    }

    private boolean mailConfigured() {
        return mailSender.isPresent() && !recipient.isBlank();
    }

    private void save(Settings updated) {
        try {
            JsonFiles.write(JSON.writer(), updated, settingsPath());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        settings = updated;
    }

    private Path settingsPath() {
        return Path.of(settingsFile).toAbsolutePath();
    }
}
