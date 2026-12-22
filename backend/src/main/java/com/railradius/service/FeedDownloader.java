package com.railradius.service;

import com.railradius.service.FeedRegistry.FeedSource;
import com.railradius.service.FeedRegistry.FeedUrl;
import com.railradius.util.FeedFiles;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Downloads a new version of a feed zip, checks it and swaps it in. The old zip is kept in {@code previous/}, which
 * the loader does not read. The download goes to a {@code .part} file first, so a reload never sees half a zip.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class FeedDownloader {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    // The largest feeds are ~500 MB
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(30);
    private static final int HTTP_OK = 200;
    private static final List<String> REQUIRED_FILES =
            List.of("stops.txt", "stop_times.txt", "trips.txt", "routes.txt");
    // Real updates grow or shrink a little; a much smaller zip is usually a truncated export or a different feed
    private static final double MIN_SIZE_RATIO_TO_CURRENT = 0.5;
    private static final int PERCENT = 100;
    private static final String PART_SUFFIX = ".part";
    static final String PREVIOUS_DIRECTORY = "previous";

    // Fills in ${...} settings in feed headers, so credentials stay out of gtfs-feeds.txt
    private final Environment environment;
    private final ThinningCheck thinningCheck;
    private final RouteTypes routeTypes = new RouteTypes();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(CONNECT_TIMEOUT)
            .sslContext(FeedTrust.sslContext())
            .build();

    /** {@code detail} is the host the new zip came from, or why every URL was rejected. */
    record Replacement(boolean replaced, String detail) {}

    /**
     * Downloads {@code feed} and replaces {@code target} with it, unless the download is no usable rail feed, is less
     * than half the size of a {@code target} that still runs, does not run today, ends before {@code target} does or
     * has hardly any trains ahead against it. One that has thinned out may be replaced by one that ends earlier. A
     * download that is a {@link FeedBundle} replaces the feed's zips with its parts that have rail routes, each
     * checked against its own current zip. A failed or rejected URL falls back to the feed's next one; if all fail,
     * the feed's zips are unchanged.
     */
    Replacement replace(FeedSource feed, Path target, LocalDate today) throws IOException, InterruptedException {
        // A fresh checkout has no GTFS directory yet
        Files.createDirectories(target.getParent());
        Path download = target.resolveSibling(target.getFileName() + PART_SUFFIX);
        List<String> rejections = new ArrayList<>();
        List<Candidate> candidates = new ArrayList<>();
        try {
            for (FeedUrl registered : feed.urls()) {
                FeedUrl url = registered.on(today);
                Optional<String> rejection = tryUrl(feed.source(), url, download, target, today, candidates);
                if (rejection.isEmpty()) {
                    swapIn(feed.source(), candidates);
                    return new Replacement(true, host(url));
                }
                log.warn("Feed {} from {} rejected: {}", feed.source(), url.url(), rejection.get());
                rejections.add(feed.urls().size() == 1 ? rejection.get() : host(url) + ": " + rejection.get());
            }
            return new Replacement(false, String.join("; ", rejections));
        } finally {
            Files.deleteIfExists(download);
            for (Candidate candidate : candidates) Files.deleteIfExists(candidate.file());
        }
    }

    /** A checked zip, {@code file}, that replaces {@code target}; {@code source} is the target's. */
    private record Candidate(String source, Path file, Path target) {}

    /** Fills candidates with the zips the download would swap in, and returns why it can't, if it can't. */
    private Optional<String> tryUrl(String source, FeedUrl url, Path download, Path target, LocalDate today,
            List<Candidate> candidates) throws InterruptedException {
        try {
            // A rejected URL's unpacked parts
            for (Candidate candidate : candidates) Files.deleteIfExists(candidate.file());
            candidates.clear();
            Optional<String> rejection = download(source, url, download);
            if (rejection.isPresent()) return rejection;
            candidates.addAll(candidates(source, download, target));
            if (candidates.isEmpty()) return Optional.of("No part of the zip has rail routes");
            for (Candidate candidate : candidates) {
                Optional<String> problem = problemWith(candidate, today);
                if (problem.isPresent()) {
                    return Optional.of(candidate.source().equals(source) ? problem.get()
                            : "Part " + candidate.source() + ": " + problem.get());
                }
            }
            return Optional.empty();
        } catch (ZipException e) {
            return Optional.of("Not a zip file");
        } catch (IOException e) {
            log.warn("Download of feed {} from {} failed", source, url.url(), e);
            return Optional.of("Download failed: " + e);
        } catch (IllegalArgumentException e) {
            // A header names a setting that isn't configured on this machine, e.g. the feed's credentials
            return Optional.of(e.getMessage());
        }
    }

    /** The download itself, or a bundle's parts with rail routes, unpacked next to their zips. */
    private List<Candidate> candidates(String source, Path download, Path target) throws IOException {
        try (ZipFile zipFile = new ZipFile(download.toFile())) {
            List<FeedBundle.Part> parts = FeedBundle.parts(zipFile);
            if (parts.isEmpty()) return List.of(new Candidate(source, download, target));
            List<Candidate> railParts = new ArrayList<>();
            for (FeedBundle.Part part : parts) {
                String partSource = FeedFiles.partSource(source, part.name());
                Path partTarget = target.resolveSibling(FeedFiles.zipName(partSource));
                Path file = partTarget.resolveSibling(partTarget.getFileName() + PART_SUFFIX);
                FeedBundle.extract(zipFile, part, file);
                if (hasRailRoutes(file, partSource)) {
                    railParts.add(new Candidate(partSource, file, partTarget));
                } else {
                    Files.delete(file);
                }
            }
            return railParts;
        }
    }

    private boolean hasRailRoutes(Path zip, String source) throws IOException {
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            return RailTripReader.hasRailRoutes(zipFile, source, routeTypes);
        } catch (ZipException e) {
            return false;
        }
    }

    /** Swaps the candidates in, and moves the feed's other zips (a bundle's parts it no longer has) out. */
    private static void swapIn(String feed, List<Candidate> candidates) throws IOException {
        Set<Path> targets = new HashSet<>();
        for (Candidate candidate : candidates) {
            swapIn(candidate.file(), candidate.target());
            targets.add(candidate.target());
        }
        Path directory = candidates.getFirst().target().getParent();
        try (Stream<Path> files = Files.list(directory)) {
            for (Path zip : files.filter(path -> isZipOf(feed, path) && !targets.contains(path)).toList()) {
                retire(zip);
            }
        }
    }

    private static boolean isZipOf(String feed, Path path) {
        String fileName = path.getFileName().toString();
        return FeedFiles.isZip(fileName) && FeedFiles.feedOfZip(fileName).equals(feed);
    }

    private static void swapIn(Path part, Path target) throws IOException {
        if (Files.exists(target)) retire(target);
        Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void retire(Path zip) throws IOException {
        Path previous = Files.createDirectories(zip.resolveSibling(PREVIOUS_DIRECTORY));
        Files.move(zip, previous.resolve(zip.getFileName()), StandardCopyOption.REPLACE_EXISTING);
    }

    private Optional<String> download(String source, FeedUrl url, Path part) throws IOException, InterruptedException {
        log.info("Downloading feed {} from {}", source, url.url());
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url.url())).timeout(DOWNLOAD_TIMEOUT);
        url.headers().forEach((name, value) -> request.header(name, environment.resolveRequiredPlaceholders(value)));
        HttpResponse<InputStream> response =
                httpClient.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        // Some servers only answer when asked for gzip (Finland), and the client doesn't unpack it
        boolean gzipped = response.headers().firstValue("Content-Encoding")
                .filter("gzip"::equalsIgnoreCase)
                .isPresent();
        try (InputStream body = response.body()) {
            if (response.statusCode() != HTTP_OK) return Optional.of("HTTP " + response.statusCode());
            try (InputStream content = gzipped ? new GZIPInputStream(body) : body) {
                Files.copy(content, part, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return Optional.empty();
    }

    private static String host(FeedUrl url) {
        return URI.create(url.url()).getAuthority();
    }

    private Optional<String> problemWith(Candidate candidate, LocalDate today) throws IOException {
        FeedTimespan download;
        try (ZipFile zipFile = new ZipFile(candidate.file().toFile())) {
            List<String> missing = REQUIRED_FILES.stream()
                    .filter(name -> GtfsCsvReader.findEntry(zipFile, name).isEmpty())
                    .toList();
            if (!missing.isEmpty()) return Optional.of("Not a GTFS feed, missing " + String.join(", ", missing));
            if (!RailTripReader.hasRailRoutes(zipFile, candidate.source(), routeTypes)) {
                return Optional.of("No rail routes in routes.txt");
            }
            Optional<FeedTimespan> read = timespan(zipFile, candidate.source());
            if (read.isEmpty()) return Optional.of("No service days in calendar.txt or calendar_dates.txt");
            download = read.get();
        }
        Optional<FeedTimespan> current = currentTimespan(candidate);
        // A new timetable year can be a fraction of the old one's size, and an expired zip is not worth protecting
        boolean currentExpired = current.isPresent() && current.get().validity().lastDay().isBefore(today);
        Optional<String> sizeProblem =
                currentExpired ? Optional.empty() : sizeProblem(candidate.file(), candidate.target());
        if (sizeProblem.isPresent()) return sizeProblem;
        Optional<String> datesProblem = datesProblem(download.validity(), today);
        if (datesProblem.isPresent() || current.isEmpty() || currentExpired) return datesProblem;
        return comparisonProblem(download, current.get(), today);
    }

    private static Optional<FeedTimespan> timespan(ZipFile zipFile, String source) throws IOException {
        return FeedTimespan.read(zipFile, source, ServiceCalendarReader.load(zipFile));
    }

    /** Of the zip a download would replace; empty if there is none or it can't be read. */
    private static Optional<FeedTimespan> currentTimespan(Candidate candidate) throws IOException {
        if (!Files.exists(candidate.target())) return Optional.empty();
        try (ZipFile zipFile = new ZipFile(candidate.target().toFile())) {
            return timespan(zipFile, candidate.source());
        } catch (ZipException e) {
            return Optional.empty();
        }
    }

    private static Optional<String> sizeProblem(Path part, Path target) throws IOException {
        if (!Files.exists(target)) return Optional.empty();
        long partBytes = Files.size(part);
        long targetBytes = Files.size(target);
        if (partBytes >= targetBytes * MIN_SIZE_RATIO_TO_CURRENT) return Optional.empty();
        return Optional.of("The download is only " + partBytes * PERCENT / targetBytes + "% of the current zip's size");
    }

    private static Optional<String> datesProblem(FeedValidity validity, LocalDate today) {
        if (validity.lastDay().isBefore(today)) return Optional.of("The download expired on " + validity.lastDay());
        if (validity.firstDay().isAfter(today)) return Optional.of("The download starts on " + validity.firstDay());
        return Optional.empty();
    }

    /**
     * A thin download is refused even when the current zip has thinned out too: it would bring next to nothing, and
     * with the old zip the busy weeks that show the feed as thinned out would be gone (#365).
     */
    private Optional<String> comparisonProblem(FeedTimespan download, FeedTimespan current, LocalDate today) {
        if (thinningCheck.isThinnedOut(download, current, today)) {
            return Optional.of("The download has only "
                    + thinningCheck.outlook(download, today).getNextWeeks() + " trains a day in the next weeks, the "
                    + "current zip's busiest week has " + thinningCheck.outlook(current, today).getBusiestWeek());
        }
        boolean fuller = thinningCheck.isThinnedOut(current, today)
                && thinningCheck.trainsAhead(download, today) > thinningCheck.trainsAhead(current, today);
        LocalDate lastDay = download.validity().lastDay();
        LocalDate currentLastDay = current.validity().lastDay();
        if (fuller || !lastDay.isBefore(currentLastDay)) return Optional.empty();
        return Optional.of("The download ends on " + lastDay + ", before the current zip (" + currentLastDay + ")");
    }
}
