package com.railradius.service;

import com.railradius.service.FeedRegistry.FeedSource;
import com.railradius.service.FeedRegistry.FeedUrl;
import com.railradius.util.FeedFiles;
import com.railradius.util.PartFiles;
import com.railradius.util.Step;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodySubscribers;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * Downloads a new version of a feed zip, checks it and swaps it in. The old zip is kept in {@code previous/}, which
 * the loader does not read; a download equal to the zip in use changes neither. The download
 * goes to a {@code .part} file first, so a reload never sees half a zip.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class FeedDownloader {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    private static final int HTTP_OK = 200;
    private static final int HTTP_NOT_MODIFIED = 304;
    private static final List<String> REQUIRED_FILES =
            List.of("stops.txt", "stop_times.txt", "trips.txt", "routes.txt");
    // An error text can quote the address, such as a redirect's: it may hold a key and is not published
    private static final Pattern URL = Pattern.compile("\\b[a-z]+://\\S+", Pattern.CASE_INSENSITIVE);
    static final String PREVIOUS_DIRECTORY = "previous";

    // Fills in ${...} settings in feed headers, so credentials stay out of gtfs-feeds.txt
    private final Environment environment;
    private final FeedGate gate;
    // For a whole download; the largest feeds are ~1 GB. The request's own timeout ends with the response's headers
    @Value("${railradius.feeds.download-timeout:PT30M}")
    private Duration downloadTimeout = Duration.ofMinutes(30);
    private final RouteTypes routeTypes = FeedRules.APP.routeTypes();
    // A publisher's server is asked for one zip at a time, also when a feed falls back to a server that others use
    private final Map<String, Object> serverTurns = new ConcurrentHashMap<>();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(CONNECT_TIMEOUT)
            .sslContext(FeedTrust.sslContext())
            .build();

    /** {@code detail} is the host the new zip came from, or why every URL was rejected. */
    record Replacement(boolean replaced, String detail) {}

    /** What a server said about the version it sent, to ask next time whether there is a newer one. */
    record Validators(String etag, String lastModified) {

        static final Validators NONE = new Validators(null, null);
    }

    /** {@code problem} is why there is no download, null if there is one or the server's version is the known one. */
    record Fetched(String problem, boolean unchanged, Validators validators) {}

    /** One zip a download holds and what the gate says about it; its {@code source} is a part's in a bundle. */
    record Judged(String source, FeedGate.Verdict verdict) {}

    /** {@code problem} is null if the feed's zips were replaced. */
    record Installation(String problem, List<Judged> judged) {}

    /**
     * Downloads {@code feed} and replaces {@code target} with it, unless the download is no usable rail feed or
     * {@link FeedGate} finds it worse than {@code target}. A failed or rejected URL falls back to the feed's next one;
     * if all fail, the feed's zips are unchanged.
     */
    Replacement replace(FeedSource feed, Path target, LocalDate today) throws IOException, InterruptedException {
        // A fresh checkout has no GTFS directory yet
        Files.createDirectories(target.getParent());
        Path download = PartFiles.partOf(target);
        List<String> rejections = new ArrayList<>();
        try {
            for (FeedUrl registered : feed.urls()) {
                FeedUrl url = registered.on(today);
                String problem = fetch(feed.source(), url, download, Validators.NONE).problem();
                if (problem == null) problem = install(feed.source(), download, target, today, false, zip -> true)
                        .problem();
                if (problem == null) return new Replacement(true, host(url));
                rejections.add(feed.urls().size() == 1 ? problem : host(url) + ": " + problem);
            }
            return new Replacement(false, String.join("; ", rejections));
        } finally {
            Files.deleteIfExists(download);
        }
    }

    /** Downloads one URL into {@code file}, unless its server says that the version of {@code known} is current. */
    Fetched fetch(String source, FeedUrl url, Path file, Validators known) throws InterruptedException {
        try {
            synchronized (serverTurns.computeIfAbsent(server(url), server -> new Object())) {
                return download(source, url, file, known);
            }
        } catch (IOException | IllegalArgumentException e) {
            // Also a header that names a setting that isn't configured on this machine, e.g. the feed's credentials
            String problem = "Download failed: " + e.getClass().getSimpleName() + " " + withoutUrls(e.getMessage());
            log.warn("Feed {}: {}", source, problem);
            return new Fetched(problem, false, Validators.NONE);
        }
    }

    /** The server downloads take turns at. An address that names none stands for itself; {@link #fetch} says why. */
    static String server(FeedUrl url) {
        try {
            return Objects.requireNonNullElse(URI.create(url.url()).getAuthority(), url.url());
        } catch (IllegalArgumentException e) {
            return url.url();
        }
    }

    static String withoutUrls(String text) {
        return text == null ? "" : URL.matcher(text).replaceAll("<url>");
    }

    /**
     * Replaces {@code target} with {@code download}. A download that is a {@link FeedBundle} replaces the feed's zips
     * with its parts that have rail routes, each checked against its own current zip. {@code force} overrides the
     * gate, never what makes a zip unusable. Nothing changes if there is a problem. A replaced zip that
     * {@code keepReplaced} accepts goes to {@code previous/}.
     */
    Installation install(String source, Path download, Path target, LocalDate today, boolean force,
                         Predicate<Path> keepReplaced) throws IOException {
        List<Candidate> candidates = new ArrayList<>();
        List<Judged> judged = new ArrayList<>();
        try {
            addCandidates(source, download, target, candidates);
            if (candidates.isEmpty()) return new Installation("No part of the zip has rail routes", judged);
            for (Candidate candidate : candidates) {
                FeedGate.Verdict verdict = verdict(candidate, today);
                // No new version to report, as of a bundle's parts from a server that can't say whether they changed
                if (verdict.problem() == null && isInUse(candidate)) continue;
                judged.add(new Judged(candidate.source(), verdict));
                if (verdict.problem() == null || force && verdict.comparison() != null) continue;
                return new Installation(candidate.source().equals(source) ? verdict.problem()
                        : "Part " + candidate.source() + ": " + verdict.problem(), judged);
            }
            swapIn(source, candidates, keepReplaced);
            return new Installation(null, judged);
        } catch (ZipException | EOFException _) {
            return new Installation("Not a zip file, or a damaged one", judged);
        } finally {
            // Parts unpacked from a bundle; the download itself is the caller's
            for (Candidate candidate : candidates) {
                if (!candidate.file().equals(download)) Files.deleteIfExists(candidate.file());
            }
        }
    }

    /** A checked zip, {@code file}, that replaces {@code target}; {@code source} is the target's. */
    private record Candidate(String source, Path file, Path target) {}

    /** Adds the download, or a bundle's parts with rail routes or a zip in use, unpacked next to their zips. */
    private void addCandidates(String source, Path download, Path target, List<Candidate> candidates)
            throws IOException {
        try (ZipFile zipFile = new ZipFile(download.toFile())) {
            List<FeedBundle.Part> parts = FeedBundle.parts(zipFile);
            if (parts.isEmpty()) candidates.add(new Candidate(source, download, target));
            for (FeedBundle.Part part : parts) {
                String partSource = FeedFiles.partSource(source, part.name());
                Path partTarget = target.resolveSibling(FeedFiles.zipName(partSource));
                Path file = PartFiles.partOf(partTarget);
                // Listed before it is unpacked, so install's cleanup deletes it even if unpacking or reading it fails
                candidates.add(new Candidate(partSource, file, partTarget));
                FeedBundle.extract(zipFile, part, file);
                // A part whose zip is in use is judged whatever it holds: left out here, that zip would go unchecked
                if (!hasRailRoutes(file, partSource) && !Files.exists(partTarget)) {
                    Files.delete(candidates.removeLast().file());
                }
            }
        }
    }

    /** False also for what can't be opened as a zip; one damaged behind its start throws. */
    private boolean hasRailRoutes(Path zip, String source) throws IOException {
        ZipFile opened;
        try {
            opened = new ZipFile(zip.toFile());
        } catch (ZipException _) {
            return false;
        }
        try (ZipFile zipFile = opened) {
            return RailTripReader.hasRailRoutes(zipFile, source, routeTypes);
        }
    }

    /** Swaps the candidates in, and moves the feed's other zips (a bundle's parts it no longer has) out. */
    private static void swapIn(String feed, List<Candidate> candidates, Predicate<Path> keepReplaced)
            throws IOException {
        // Listed before anything moves, so a directory that can't be listed rejects the download with the zips unchanged
        List<Path> zips = zipsIn(candidates.getFirst().target().getParent());
        Set<Path> targets = new HashSet<>();
        for (Candidate candidate : candidates) {
            targets.add(candidate.target());
            // The same version again, as a bundle's for its second part: previous/ keeps the one from before
            if (isInUse(candidate)) continue;
            if (Files.exists(candidate.target()) && keepReplaced.test(candidate.target())) retire(candidate.target());
            Files.move(candidate.file(), candidate.target(), StandardCopyOption.ATOMIC_MOVE);
            // In use since now: a refused one can have been downloaded long before
            Files.setLastModifiedTime(candidate.target(), FileTime.from(Instant.now()));
        }
        for (Path zip : zips) {
            if (FeedFiles.isOfFeed(zip, feed) && !targets.contains(zip)) retire(zip);
        }
    }

    /** Whether the zip it would replace holds the same bytes. */
    private static boolean isInUse(Candidate candidate) throws IOException {
        return Files.exists(candidate.target()) && Files.mismatch(candidate.file(), candidate.target()) < 0;
    }

    /** {@link FeedFiles#zips} failing like any other I/O of a download. */
    private static List<Path> zipsIn(Path directory) throws IOException {
        try {
            return FeedFiles.zips(directory);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Where the version of a zip before the one in use is kept. */
    static Path previousZip(Path zip) {
        return zip.resolveSibling(PREVIOUS_DIRECTORY).resolve(zip.getFileName());
    }

    private static void retire(Path zip) throws IOException {
        Path previous = previousZip(zip);
        Files.createDirectories(previous.getParent());
        Files.move(zip, previous, StandardCopyOption.REPLACE_EXISTING);
    }

    private Fetched download(String source, FeedUrl url, Path file, Validators known)
            throws IOException, InterruptedException {
        log.info("Downloading feed {}", source);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url.url())).timeout(downloadTimeout);
        url.headers().forEach((name, value) -> request.header(name, environment.resolveRequiredPlaceholders(value)));
        if (known.etag() != null) request.header("If-None-Match", known.etag());
        if (known.lastModified() != null) request.header("If-Modified-Since", known.lastModified());
        HttpResponse<Path> response = send(request.build(), file);
        if (response.statusCode() == HTTP_NOT_MODIFIED) return new Fetched(null, true, known);
        if (response.statusCode() != HTTP_OK) {
            return new Fetched("HTTP " + response.statusCode(), false, Validators.NONE);
        }
        // Some servers only answer when asked for gzip (Finland), and the client doesn't unpack it
        if (response.headers().firstValue("Content-Encoding").filter("gzip"::equalsIgnoreCase).isPresent()) {
            unpack(file);
        }
        return new Fetched(null, false, new Validators(response.headers().firstValue("ETag").orElse(null),
                response.headers().firstValue("Last-Modified").orElse(null)));
    }

    /** Sends the request and writes a 200's body to {@code file}, all within the timeout, as a server can stall. */
    private HttpResponse<Path> send(HttpRequest request, Path file) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<Path>> response = httpClient.sendAsync(request, info ->
                info.statusCode() == HTTP_OK
                        ? BodySubscribers.ofFile(file, CREATE, WRITE, TRUNCATE_EXISTING)
                        : BodySubscribers.replacing(file));
        try {
            return response.get(downloadTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            throw new HttpTimeoutException("not finished within " + downloadTimeout.toSeconds() + " s");
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException cause ? cause : new IOException(e.getCause());
        } finally {
            // Of a download still running, this closes its connection
            response.cancel(true);
        }
    }

    private static void unpack(Path file) throws IOException {
        Path packed = file.resolveSibling(file.getFileName() + ".gz");
        Files.move(file, packed, StandardCopyOption.REPLACE_EXISTING);
        try (InputStream content = new GZIPInputStream(Files.newInputStream(packed))) {
            Files.copy(content, file);
        } finally {
            Files.delete(packed);
        }
    }

    private static String host(FeedUrl url) {
        return URI.create(url.url()).getAuthority();
    }

    private FeedGate.Verdict verdict(Candidate candidate, LocalDate today) throws IOException {
        try (ZipFile zipFile = new ZipFile(candidate.file().toFile())) {
            List<String> missing = REQUIRED_FILES.stream()
                    .filter(name -> GtfsCsvReader.findEntry(zipFile, name).isEmpty())
                    .toList();
            if (!missing.isEmpty()) return FeedGate.refused("Not a GTFS feed, missing " + String.join(", ", missing));
            if (!RailTripReader.hasRailRoutes(zipFile, candidate.source(), routeTypes)) {
                return FeedGate.refused("No rail routes in routes.txt");
            }
            // Beside the download's, as each takes seconds for a big feed
            Step<Optional<FeedProfile>> inUse = Step.start("profile-in-use", () -> currentProfile(candidate, today));
            Optional<FeedProfile> download;
            try {
                download = FeedProfile.read(zipFile, candidate.source(), today);
            } finally {
                // Windows can't move the zip in use while it is read
                inUse.await();
            }
            if (download.isEmpty()) {
                return FeedGate.refused("No service days in calendar.txt or calendar_dates.txt");
            }
            // As it is, not wrapped: what is thrown decides what is said about the download
            if (inUse.failure() instanceof IOException e) throw e;
            return gate.judge(download.get(), inUse.join(), today);
        }
    }

    /** Of the zip a download would replace; empty if there is none or it can't be read. */
    private static Optional<FeedProfile> currentProfile(Candidate candidate, LocalDate today) throws IOException {
        if (!Files.exists(candidate.target())) return Optional.empty();
        try (ZipFile zipFile = new ZipFile(candidate.target().toFile())) {
            return FeedProfile.read(zipFile, candidate.source(), today);
        } catch (ZipException _) {
            return Optional.empty();
        }
    }
}
