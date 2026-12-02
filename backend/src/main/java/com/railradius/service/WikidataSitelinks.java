package com.railradius.service;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Fetches the Wikipedia article titles of Wikidata items (#205) from the Wikidata Query Service: one SPARQL query for
 * {@link #IDS_PER_REQUEST} items' sitelinks in the wanted languages, two queries at once. Not the wbgetentities API:
 * it takes 50 items per request and answered Europe's 17,000 cities and towns with a 429 and a minute's Retry-After
 * after every few requests (33 min); the query service took about 15 s per 2,000 items without one.
 */
@Slf4j
final class WikidataSitelinks {

    private static final URI QUERY_SERVICE = URI.create("https://query.wikidata.org/sparql");
    // A generic client name, as the requests leave the machine
    private static final String USER_AGENT = "station-name-build/1.0 (Java HttpClient)";
    static final int IDS_PER_REQUEST = 2_000;
    // The service allows 60 s of query time per minute and client; one query takes 10-30 s
    private static final int PARALLEL_REQUESTS = 2;
    private static final int ATTEMPTS = 6;
    private static final Duration FIRST_BACKOFF = Duration.ofSeconds(5);
    // The service stops a query after 60 s
    private static final Duration TIMEOUT = Duration.ofSeconds(90);
    private static final int OK = 200, TOO_MANY_REQUESTS = 429, SERVER_ERROR = 500;
    private static final String ENTITY_PREFIX = "http://www.wikidata.org/entity/";
    // What goes into the query unquoted
    private static final Pattern WIKIDATA_ID = Pattern.compile("Q[1-9][0-9]*");
    private static final Pattern LANGUAGE = Pattern.compile("[a-z]{2,3}(-[a-z]+)*");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI queryService;
    private final Duration firstBackoff;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    WikidataSitelinks() {
        this(QUERY_SERVICE, FIRST_BACKOFF);
    }

    WikidataSitelinks(URI queryService, Duration firstBackoff) {
        this.queryService = queryService;
        this.firstBackoff = firstBackoff;
    }

    /**
     * Hands each item's titles by language to onTitles, from several threads; an item without an article in a
     * language has no title for it. Throws when a query still fails after {@link #ATTEMPTS} tries, after the queries
     * running then have finished.
     */
    void fetch(List<String> wikidataIds, List<String> languages, BiConsumer<String, Map<String, String>> onTitles)
            throws IOException, InterruptedException {
        wikidataIds.stream().filter(id -> !WIKIDATA_ID.matcher(id).matches()).findAny().ifPresent(id -> {
            throw new IllegalArgumentException("No Wikidata ID: " + id);
        });
        languages.stream().filter(language -> !LANGUAGE.matcher(language).matches()).findAny().ifPresent(language -> {
            throw new IllegalArgumentException("No language code: " + language);
        });
        Queue<List<String>> batches = new ConcurrentLinkedQueue<>();
        for (int from = 0; from < wikidataIds.size(); from += IDS_PER_REQUEST) {
            batches.add(wikidataIds.subList(from, Math.min(from + IDS_PER_REQUEST, wikidataIds.size())));
        }
        AtomicReference<IOException> failure = new AtomicReference<>();
        // Virtual threads, as the build runs outside Spring and its executors; the queue bounds the queries at once
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < Math.min(PARALLEL_REQUESTS, batches.size()); i++) {
            workers.add(Thread.ofVirtual().start(() -> work(batches, languages, onTitles, failure)));
        }
        for (Thread worker : workers) worker.join();
        if (failure.get() != null) throw failure.get();
    }

    private void work(Queue<List<String>> batches, List<String> languages,
                      BiConsumer<String, Map<String, String>> onTitles, AtomicReference<IOException> failure) {
        for (List<String> batch = batches.poll(); batch != null && failure.get() == null; batch = batches.poll()) {
            try {
                titles(batch, languages).forEach(onTitles);
            } catch (IOException e) {
                failure.compareAndSet(null, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private Map<String, Map<String, String>> titles(List<String> ids, List<String> languages)
            throws IOException, InterruptedException {
        String form = "query=" + URLEncoder.encode(query(ids, languages), StandardCharsets.UTF_8);
        Duration backoff = firstBackoff;
        for (int attempt = 1; ; attempt++) {
            Duration wait = backoff;
            Optional<HttpResponse<String>> response = send(form, attempt);
            if (response.isPresent()) {
                int status = response.get().statusCode();
                if (status == OK) {
                    try {
                        return parse(response.get().body(), ids, languages);
                    } catch (IOException e) {
                        // A query that times out while its answer streams ends in a broken body after the 200
                        log.info("Wikidata sent a broken answer: {}", e.getMessage());
                    }
                } else if (status == TOO_MANY_REQUESTS || status >= SERVER_ERROR) {
                    wait = retryAfter(response.get()).orElse(backoff);
                } else {
                    throw new IOException("Wikidata answered HTTP " + status + " for " + ids.getFirst() + "…");
                }
            }
            if (attempt == ATTEMPTS) {
                throw new IOException("Wikidata still busy after " + ATTEMPTS + " tries for " + ids.getFirst() + "…");
            }
            log.info("Wikidata busy, asking again in {} s", wait.toSeconds());
            Thread.sleep(wait);
            backoff = backoff.multipliedBy(2);
        }
    }

    /** Empty when the connection failed and another attempt is left. */
    private Optional<HttpResponse<String>> send(String form, int attempt) throws IOException, InterruptedException {
        try {
            return Optional.of(http.send(request(form), HttpResponse.BodyHandlers.ofString()));
        } catch (IOException e) {
            if (attempt == ATTEMPTS) throw e;
            log.debug("Wikidata request failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private HttpRequest request(String form) {
        return HttpRequest.newBuilder(queryService).timeout(TIMEOUT)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/sparql-results+json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
    }

    /**
     * Each item's article in each language's Wikipedia: the article is about the item, or about the item it was merged
     * into (owl:sameAs; OSM still names some merged items), and part of that site. A UNION, as OPTIONAL with COALESCE
     * timed out.
     */
    static String query(List<String> ids, List<String> languages) {
        String items = ids.stream().map(id -> "wd:" + id).collect(Collectors.joining(" "));
        String sites = languages.stream().map(language -> "(<https://" + language + ".wikipedia.org/> \"" + language
                + "\")").collect(Collectors.joining(" "));
        return "SELECT ?item ?lang ?title WHERE { VALUES ?item { " + items + " } VALUES (?site ?lang) { " + sites
                + " } { ?article schema:about ?item } UNION { ?item owl:sameAs ?target . ?article schema:about ?target }"
                + " ?article schema:isPartOf ?site ; schema:name ?title . }";
    }

    /** Each asked-for item's titles by language; an item Wikidata doesn't know gets none. */
    static Map<String, Map<String, String>> parse(String body, List<String> ids, List<String> languages)
            throws IOException {
        JsonNode bindings;
        try {
            bindings = JSON.readTree(body).path("results").path("bindings");
        } catch (JacksonException e) {
            throw new IOException("Wikidata sent no JSON", e);
        }
        if (!bindings.isArray()) throw new IOException("Wikidata sent no query results");
        Map<String, Map<String, String>> titles = new HashMap<>();
        ids.forEach(id -> titles.put(id, new HashMap<>()));
        for (JsonNode row : bindings) {
            String id = row.path("item").path("value").asString("").replace(ENTITY_PREFIX, "");
            String language = row.path("lang").path("value").asString("");
            Map<String, String> byLanguage = titles.get(id);
            if (byLanguage != null && languages.contains(language)) {
                byLanguage.put(language, row.path("title").path("value").asString());
            }
        }
        return titles;
    }

    private static Optional<Duration> retryAfter(HttpResponse<?> response) {
        return response.headers().firstValue("Retry-After").filter(value -> value.matches("\\d+"))
                .map(seconds -> Duration.ofSeconds(Long.parseLong(seconds)));
    }
}
