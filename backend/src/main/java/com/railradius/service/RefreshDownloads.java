package com.railradius.service;

import com.railradius.service.FeedDownloader.Fetched;
import com.railradius.service.FeedDownloader.Installation;
import com.railradius.service.FeedDownloader.Validators;
import com.railradius.service.FeedRegistry.FeedSource;
import com.railradius.service.FeedRegistry.FeedUrl;
import com.railradius.util.ContentVersion;
import com.railradius.util.FeedFiles;
import com.railradius.util.Step;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * How {@link DataRefresh} brings the zips up to date: several publishers' servers are asked at once, and each new
 * version is judged and taken in use where {@link FeedGate} lets it, one feed at a time.
 */
@Slf4j
@RequiredArgsConstructor
class RefreshDownloads {

    static final String PUT_BACK = "Put back by hand until the publisher has a newer version";
    // The publishers' servers are what a run waits for most
    private static final int SERVERS_AT_ONCE = 4;

    private final FeedDownloader downloader;
    private final GtfsDirectory gtfsDirectory;
    private final SimpleAsyncTaskExecutor feedDownloadExecutor;

    // The refresh's folder, which keeps the refused zips
    @Value("${railradius.refresh.directory}")
    private Path directory;

    // What visitors get now; missing before the first deploy
    @Value("${railradius.refresh.served-store}")
    private Path servedStore;

    /**
     * A thread per server, {@value #SERVERS_AT_ONCE} at once: {@code execute} waits for a free one. Daemon threads
     * that nothing interrupts, so a run that is stopped ends as a process with one thread would.
     */
    @Bean
    static SimpleAsyncTaskExecutor feedDownloadExecutor() {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("feed-download-");
        executor.setConcurrencyLimit(SERVERS_AT_ONCE);
        executor.setDaemon(true);
        return executor;
    }

    /**
     * Updates each feed and its entry in {@code state}, which is written to {@code stateFile} after each. The feeds of
     * one server go one after the other in the order given; {@code zipsInUse} tell which server has the most to
     * download, which is started first.
     */
    void updateAll(List<FeedSource> feeds, List<Path> zipsInUse, RefreshState state, Path stateFile, LocalDate today)
            throws IOException {
        // Their order in the file, whichever is done first
        feeds.forEach(feed -> state.feeds().putIfAbsent(feed.source(), RefreshState.Feed.NEW));
        // A failure that ends the run, such as a full disk, starts no further feed
        AtomicBoolean broken = new AtomicBoolean();
        List<Step<Void>> servers = new ArrayList<>();
        for (List<FeedSource> ofServer : byServer(feeds, zipsInUse, today)) {
            Step<Void> server = new Step<>(() -> {
                for (FeedSource feed : ofServer) {
                    if (broken.get()) break;
                    boolean done = false;
                    try {
                        updateOne(feed, state, stateFile, today);
                        done = true;
                    } finally {
                        if (!done) broken.set(true);
                    }
                }
                return null;
            });
            feedDownloadExecutor.execute(server);
            servers.add(server);
        }
        // All of them first, so that none is cut off while it swaps a zip
        servers.forEach(Step::await);
        for (Step<Void> server : servers) {
            if (server.failure() instanceof IOException e) throw e;
            server.join();
        }
    }

    private static List<List<FeedSource>> byServer(List<FeedSource> feeds, List<Path> zipsInUse, LocalDate today) {
        return feeds.stream()
                .collect(Collectors.groupingBy(feed -> FeedDownloader.server(feed.urls().getFirst().on(today)),
                        LinkedHashMap::new, Collectors.toList()))
                .values().stream()
                .sorted(Comparator.<List<FeedSource>>comparingLong(ofServer -> bytes(ofServer, zipsInUse)).reversed())
                .toList();
    }

    /** The size of the zips in use tells how long a server's downloads will take. */
    private static long bytes(List<FeedSource> feeds, List<Path> zipsInUse) {
        List<String> sources = feeds.stream().map(FeedSource::source).toList();
        return zipsInUse.stream()
                .filter(zip -> sources.contains(FeedFiles.feedOfZip(zip.getFileName().toString())))
                .mapToLong(zip -> zip.toFile().length())
                .sum();
    }

    private void updateOne(FeedSource feed, RefreshState state, Path stateFile, LocalDate today)
            throws IOException, InterruptedException {
        RefreshState.Feed before;
        synchronized (state) {
            before = state.feed(feed.source());
        }
        RefreshState.Feed after = updateSafely(feed, before, today);
        synchronized (state) {
            state.feeds().put(feed.source(), after);
            // Written after each feed, so a run that is cut off loses nothing
            state.write(stateFile);
        }
    }

    /** Empty also if the file can't be read, as after a power cut: then a new store is built and brings another. */
    Optional<BuildInfo> servedBuild() {
        try {
            return BuildInfo.read(BuildInfo.fileOf(servedStore));
        } catch (IOException e) {
            log.warn("No usable build info of the served store", e);
            return Optional.empty();
        }
    }

    /** One feed's trouble, such as a zip that can't be read, must not keep the others from being updated. */
    private RefreshState.Feed updateSafely(FeedSource feed, RefreshState.Feed before, LocalDate today)
            throws InterruptedException {
        try {
            return update(feed, before, today);
        } catch (IOException | RuntimeException e) {
            String problem = "Not updated: " + FeedDownloader.withoutUrls(e.toString());
            log.error("Feed {}: {}", feed.source(), problem);
            return withProblem(before, problem, before.held(), today);
        }
    }

    private RefreshState.Feed update(FeedSource feed, RefreshState.Feed last, LocalDate today)
            throws IOException, InterruptedException {
        Path held = heldZip(feed.source());
        // A run cut off after a zip was taken over leaves the state from before
        RefreshState.Feed before = last.held() && !Files.exists(held) ? withoutProblem(last) : last;
        Path download = held.resolveSibling(held.getFileName() + ".part");
        Files.createDirectories(held.getParent());
        List<String> problems = new ArrayList<>();
        try {
            for (FeedUrl registered : feed.urls()) {
                FeedUrl url = registered.on(today);
                String urlKey = ContentVersion.of(url.url().getBytes(StandardCharsets.UTF_8));
                boolean known = urlKey.equals(before.urlKey());
                Fetched fetched = downloader.fetch(feed.source(), url, download,
                        known ? before.validators() : Validators.NONE);
                if (fetched.problem() != null) {
                    problems.add(fetched.problem());
                    continue;
                }
                if (PUT_BACK.equals(before.problem())
                        && (fetched.unchanged() || Files.mismatch(download, held) < 0)) return before;
                if (fetched.unchanged() && !before.held()) return withoutProblem(before);
                // A refused version is judged again: the zip in use has fewer days ahead every day
                if (!fetched.unchanged()) Files.move(download, held, StandardCopyOption.REPLACE_EXISTING);
                RefreshState.Feed asked = new RefreshState.Feed(urlKey, fetched.validators(), before.problem(),
                        before.problemSince(), true, before.changes());
                RefreshState.Feed after = installHeld(feed.source(), asked, today, false);
                if (after.problem() == null || feed.urls().getLast() == registered) return after;
                problems.add(after.problem());
            }
            return withProblem(before, String.join("; ", problems), before.held(), today);
        } finally {
            Files.deleteIfExists(download);
        }
    }

    /** One feed at a time: judging one needs much of the memory. */
    synchronized RefreshState.Feed installHeld(String source, RefreshState.Feed feed, LocalDate today, boolean force)
            throws IOException {
        Path held = heldZip(source);
        Files.createDirectories(gtfsDirectory.path());
        Path inUse = gtfsDirectory.path().resolve(FeedFiles.zipName(source));
        if (Files.exists(inUse) && Files.mismatch(held, inUse) < 0) {
            // A server without validators sends the same zip each time
            Files.delete(held);
            return withoutProblem(feed);
        }
        Installation installation = downloader.install(source, held, inUse, today, force, this::isWorthKeeping);
        if (installation.problem() != null) {
            log.warn("Feed {} kept as it is: {}", source, installation.problem());
            return withProblem(feed, installation.problem(), true, today);
        }
        // Moved into place, except for a bundle, whose parts were
        Files.deleteIfExists(held);
        List<RefreshState.Change> changes = new ArrayList<>(feed.changes());
        installation.judged().forEach(judged -> changes.add(new RefreshState.Change(Instant.now(), judged.source(),
                force, judged.verdict().notes(), judged.verdict().comparison())));
        return new RefreshState.Feed(feed.urlKey(), feed.validators(), null, null, false, changes);
    }

    private static RefreshState.Feed withoutProblem(RefreshState.Feed feed) {
        return new RefreshState.Feed(feed.urlKey(), feed.validators(), null, null, false, feed.changes());
    }

    private static RefreshState.Feed withProblem(RefreshState.Feed feed, String problem, boolean held,
                                                 LocalDate today) {
        LocalDate since = feed.problemSince() == null ? today : feed.problemSince();
        return new RefreshState.Feed(feed.urlKey(), feed.validators(), problem, since, held, feed.changes());
    }

    /** Of several versions since the served store was built, only the one that is in it is worth going back to. */
    private boolean isWorthKeeping(Path replacedZip) {
        try {
            Instant inUseSince = Files.getLastModifiedTime(replacedZip).toInstant();
            return !Files.exists(previousZip(replacedZip))
                    || servedBuild().filter(served -> inUseSince.isAfter(served.builtAt())).isEmpty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Path previousZip(Path inUse) {
        return inUse.resolveSibling(FeedDownloader.PREVIOUS_DIRECTORY).resolve(inUse.getFileName());
    }

    Path heldZip(String source) {
        return directory.resolve("held").resolve(FeedFiles.zipName(source));
    }
}
