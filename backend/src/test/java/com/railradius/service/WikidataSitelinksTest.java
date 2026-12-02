package com.railradius.service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WikidataSitelinksTest {

    private static final List<String> EN_DE = List.of("en", "de");
    private static final Pattern ITEM = Pattern.compile("wd:(Q\\d+)");

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void titlesComeInBatchesOfOneQueryEach() throws Exception {
        Queue<Integer> batchSizes = new ConcurrentLinkedQueue<>();
        URI service = serve(exchange -> {
            List<String> ids = ids(exchange);
            batchSizes.add(ids.size());
            respond(exchange, 200, results(ids.stream().map(id -> row(id, "en", id + " en")).toList()));
        });
        List<String> ids = IntStream.rangeClosed(1, 4_500).mapToObj(i -> "Q" + i).toList();
        Map<String, Map<String, String>> titles = new ConcurrentHashMap<>();

        new WikidataSitelinks(service, Duration.ZERO).fetch(ids, EN_DE, titles::put);

        assertThat(batchSizes).containsExactlyInAnyOrder(2_000, 2_000, 500);
        assertThat(titles).hasSize(4_500).containsEntry("Q4500", Map.of("en", "Q4500 en"));
    }

    @Test
    void aTooManyRequestsAnswerIsAskedAgainAfterItsRetryAfter() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        URI service = serve(exchange -> {
            if (calls.incrementAndGet() == 1) {
                exchange.getResponseHeaders().add("Retry-After", "0");
                respond(exchange, 429, "");
            } else {
                respond(exchange, 200, results(List.of(row("Q490", "de", "Mailand"))));
            }
        });
        Map<String, Map<String, String>> titles = new ConcurrentHashMap<>();

        new WikidataSitelinks(service, Duration.ZERO).fetch(List.of("Q490"), EN_DE, titles::put);

        assertThat(calls).hasValue(2);
        assertThat(titles).containsExactly(Map.entry("Q490", Map.of("de", "Mailand")));
    }

    @Test
    void aBrokenAnswerIsAskedAgain() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        URI service = serve(exchange -> {
            String body = results(List.of(row("Q490", "en", "Milan")));
            respond(exchange, 200, calls.incrementAndGet() == 1 ? body.substring(0, body.length() / 2) : body);
        });
        Map<String, Map<String, String>> titles = new ConcurrentHashMap<>();

        new WikidataSitelinks(service, Duration.ZERO).fetch(List.of("Q490"), EN_DE, titles::put);

        assertThat(calls).hasValue(2);
        assertThat(titles).containsExactly(Map.entry("Q490", Map.of("en", "Milan")));
    }

    @Test
    void aClientErrorFailsAtOnce() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        URI service = serve(exchange -> {
            calls.incrementAndGet();
            respond(exchange, 403, "");
        });

        assertThatThrownBy(() -> new WikidataSitelinks(service, Duration.ZERO).fetch(List.of("Q1"), EN_DE, (id, titles) -> { }))
                .isInstanceOf(IOException.class).hasMessageContaining("403");
        assertThat(calls).hasValue(1);
    }

    @Test
    void whatGoesIntoTheQueryUnquotedIsChecked() {
        WikidataSitelinks sitelinks = new WikidataSitelinks(URI.create("http://127.0.0.1:1/"), Duration.ZERO);

        assertThatThrownBy(() -> sitelinks.fetch(List.of("Q1 }"), EN_DE, (id, titles) -> { }))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sitelinks.fetch(List.of("Q1"), List.of("en\""), (id, titles) -> { }))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theQueryAsksForEachLanguagesWikipediaAndFollowsMergedItems() {
        assertThat(WikidataSitelinks.query(List.of("Q1", "Q2"), EN_DE))
                .contains("VALUES ?item { wd:Q1 wd:Q2 }")
                .contains("?item owl:sameAs ?target")
                .contains("(<https://en.wikipedia.org/> \"en\") (<https://de.wikipedia.org/> \"de\")");
    }

    @Test
    void itemsWithoutArticlesGetNoTitlesAndRowsOfOtherItemsOrLanguagesAreIgnored() throws IOException {
        String body = results(List.of(row("Q2", "en", "Vienna"), row("Q2", "de", "Wien"), row("Q9", "en", "Other"),
                row("Q2", "fr", "Vienne")));

        assertThat(WikidataSitelinks.parse(body, List.of("Q1", "Q2"), EN_DE)).isEqualTo(Map.of(
                "Q1", Map.of(), "Q2", Map.of("en", "Vienna", "de", "Wien")));
        assertThatThrownBy(() -> WikidataSitelinks.parse("{}", List.of("Q1"), EN_DE))
                .isInstanceOf(IOException.class);
    }

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private URI serve(Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/sparql", handler::handle);
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/sparql");
    }

    /** The items the posted query asks for. */
    private static List<String> ids(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String query = URLDecoder.decode(body.substring("query=".length()), StandardCharsets.UTF_8);
        Matcher matcher = ITEM.matcher(query);
        return matcher.results().map(match -> match.group(1)).toList();
    }

    private static String row(String id, String language, String title) {
        return "{\"item\":{\"type\":\"uri\",\"value\":\"http://www.wikidata.org/entity/" + id + "\"},"
                + "\"lang\":{\"type\":\"literal\",\"value\":\"" + language + "\"},"
                + "\"title\":{\"type\":\"literal\",\"xml:lang\":\"" + language + "\",\"value\":\"" + title + "\"}}";
    }

    private static String results(List<String> rows) {
        return "{\"head\":{\"vars\":[\"item\",\"lang\",\"title\"]},\"results\":{\"bindings\":["
                + String.join(",", rows) + "]}}";
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
