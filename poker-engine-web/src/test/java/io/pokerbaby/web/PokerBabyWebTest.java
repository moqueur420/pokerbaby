package io.pokerbaby.web;

import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.ModelOutput;

import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.OptionalDouble;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PokerBabyWebTest {
    private PokerBabyWeb app;
    private HttpClient client;

    @BeforeEach
    void start() throws IOException {
        app = new PokerBabyWeb(0);
        client = HttpClient.newBuilder().cookieHandler(new CookieManager())
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void stop() {
        client.close();
        app.close();
    }

    @Test
    void servesAllBundledAssetsAndDoesNotExposeArbitraryPaths() throws Exception {
        for (String path : new String[]{"/", "/app.js", "/style.css", "/favicon.svg"}) {
            HttpResponse<String> response = get(path);
            assertEquals(200, response.statusCode(), path);
            assertFalse(response.body().isBlank());
            assertTrue(response.headers().firstValue("Content-Security-Policy").isPresent());
        }
        assertEquals("text/html; charset=utf-8", get("/").headers().firstValue("Content-Type").orElseThrow());
        assertEquals(404, get("/build.gradle.kts").statusCode());
    }

    @Test
    void keepsBrowserSessionsSeparateAndRefreshRetainsTheCurrentHand() throws Exception {
        HttpResponse<String> first = get("/api/state");
        assertEquals(200, first.statusCode());
        assertTrue(first.headers().firstValue("Set-Cookie").orElseThrow().contains("HttpOnly; SameSite=Strict"));
        assertTrue(first.body().contains("\"opponentCards\":[]"));
        assertEquals(200, post("/api/action", target(first) + "&version=0&type=FOLD").statusCode());
        assertTrue(get("/api/state").body().contains("\"complete\":true"));
        try (HttpClient other = HttpClient.newHttpClient()) {
            HttpResponse<String> separate = other.send(HttpRequest.newBuilder(uri("/api/state")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(separate.body().contains("\"complete\":false"));
            assertTrue(separate.body().contains("\"version\":0"));
        }
        assertTrue(get("/api/state").body().contains("\"version\":1"));
    }

    @Test
    void invalidMatchSettingsAndMidHandChangesKeepTheTableAndReplay() throws Exception {
        var state = get("/api/state");
        var fields = target(state) + "&version=0";
        String query = "/api/replay?hand=1&matchId=" + id(state, "matchId");
        var replay = get(query);
        for (String invalid : java.util.List.of("agentId=calling", "agentId=", "agentId=RANDOM-v1",
                "buttonSeat=2", "buttonSeat=-1", "humanStack=0", "botStack=1000000000001",
                "botStack=9.5", "humanStack=9223372036854775808", "bigBlind=0", "smallBlind=-5",
                "smallBlind=51&bigBlind=50", "bigBlind=1000000000001", "smallBlind=",
                "agentId=tight-v1&agentId=calling-v1", "unknown=1")) {
            assertError(post("/api/new", fields + "&" + invalid), 400, "INVALID_REQUEST");
        }
        assertError(post("/api/action", fields + "&type=FOLD&agentId=random-v1"), 400, "INVALID_REQUEST");
        assertEquals(state.body(), get("/api/state").body());
        assertEquals(replay.body(), get(query).body());
    }

    @ParameterizedTest
    @ValueSource(strings = {"heuristic-v1", "calling-v1", "tight-v1", "aggressive-v1", "random-v1"})
    void selectsOpponentOnlyForTheNewMatch(String agentId) throws Exception {
        var initial = get("/api/state");
        String fields = target(initial) + "&version=0&agentId=" + agentId;
        var selected = post("/api/new", fields);
        assertEquals(200, selected.statusCode());
        String selection = "\"agentId\":\"" + agentId + "\"";
        assertTrue(selected.body().contains(selection));
        assertTrue(selected.body().contains("\"stacks\":[9950,9900]"));
        assertError(post("/api/new", fields), 409, "MATCH_CHANGED");
        assertEquals(selected.body(), get("/api/state").body());
        var played = post("/api/action", target(selected) + "&version=1&type=CALL");
        assertEquals(200, played.statusCode());
        assertTrue(played.body().contains(selection));
        var replay = get("/api/replay?hand=1&matchId=" + id(played, "matchId"));
        assertTrue(replay.body().contains(selection));
        try (var other = HttpClient.newHttpClient()) {
            assertTrue(get(other, "/api/state").body().contains("\"agentId\":\"heuristic-v1\""));
        }
        var defaults = post("/api/new", target(played) + "&version=2");
        assertEquals(200, defaults.statusCode());
        assertTrue(defaults.body().contains("\"agentId\":\"heuristic-v1\""));
    }

    @Test
    void ag14EachCookieKeepsItsOwnOpponentAcrossRefreshesAndNewMatches() throws Exception {
        app.close();
        var sessions = new AtomicInteger();
        var model = new AgentFactory.Model(WebOpponentTest.MODEL, () -> input ->
                new ModelOutput.Selected(input, WebOpponentTest.MODEL, 4, OptionalDouble.empty(), OptionalDouble.empty()));
        app = new PokerBabyWeb(0, () -> sessions.getAndIncrement() == 0 ? GameSession.DEFAULT_OPPONENT : model);
        var human = get("/api/state");
        try (var other = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
            var initial = get(other, "/api/state");
            assertError(post(other, "/api/new", target(initial) + "&version=0&agentId=calling-v1"),
                    400, "INVALID_REQUEST");
            assertEquals(initial.body(), get(other, "/api/state").body());
            var modelRaised = post(other, "/api/action", target(initial) + "&version=0&type=CALL");
            assertEquals(200, modelRaised.statusCode());
            assertTrue(modelRaised.body().contains("\"pot\":10100"));
            assertTrue(modelRaised.body().contains("\"opponentCards\":[]"));
            assertFalse(modelRaised.body().contains(WebOpponentTest.MODEL.agentId()));
            assertEquals(human.body(), get("/api/state").body());

            var normal = post("/api/action", target(human) + "&version=0&type=CALL");
            assertEquals(200, normal.statusCode());
            assertFalse(normal.body().contains("\"pot\":10100"));
            assertEquals(modelRaised.body(), get(other, "/api/state").body());
            var reset = post(other, "/api/new", target(modelRaised) + "&version=1");
            var again = post(other, "/api/action", target(reset) + "&version=2&type=CALL");
            assertEquals(200, again.statusCode());
            assertTrue(again.body().contains("\"pot\":10100"));
            assertEquals(normal.body(), get("/api/state").body());
            assertEquals(2, sessions.get());
        }
    }

    @Test
    void failedModelDecisionDoesNotPublishAPartialTurnOrLeakAnyPrivateData() throws Exception {
        app.close();
        var calls = new AtomicInteger();
        app = new PokerBabyWeb(0, () -> new AgentFactory.Model(WebOpponentTest.MODEL, () -> input -> {
            calls.incrementAndGet();
            // Check preflop, then select an illegal fold when opening the flop.
            int index = input.features().board().isEmpty() ? 1 : 0;
            return new ModelOutput.Selected(input, WebOpponentTest.MODEL, index,
                    OptionalDouble.empty(), OptionalDouble.empty());
        }));
        var initial = get("/api/state");
        String query = "/api/replay?hand=1&matchId=" + id(initial, "matchId");
        var before = get(query);
        var failed = post("/api/action", target(initial) + "&version=0&type=CALL");
        assertError(failed, 500, "INTERNAL_ERROR");
        assertEquals(2, calls.get());
        assertFalse(failed.body().contains("action index"));
        assertFalse(failed.body().contains("holeCards"));
        assertEquals(initial.body(), get("/api/state").body());
        assertEquals(before.body(), get(query).body());
    }

    @Test
    void rejectsIllegalStaleAndCrossOriginCommands() throws Exception {
        String ids = target(get("/api/state")) + "&";
        assertEquals(400, post("/api/action", ids + "version=0&type=RAISE&to=199").statusCode());
        assertEquals(400, post("/api/action", ids + "version=0&type=CHECK").statusCode());
        assertTrue(get("/api/state").body().contains("\"version\":0"));
        assertEquals(200, post("/api/action", ids + "version=0&type=FOLD").statusCode());
        assertEquals(409, post("/api/action", ids + "version=0&type=FOLD").statusCode());
        HttpRequest foreign = HttpRequest.newBuilder(uri("/api/new"))
                .header("Origin", "https://example.org")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("version=1")).build();
        assertEquals(403, client.send(foreign, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertTrue(get("/api/state").body().contains("\"version\":1"));
    }

    @Test
    void enforcesMethodsContentTypesAndBodyLimits() throws Exception {
        assertEquals(405, get("/api/action").statusCode());
        assertEquals(405, post("/api/state", "").statusCode());
        assertEquals(404, get("/api/missing").statusCode());
        assertEquals(413, post("/api/new", "a=" + "x".repeat(4096)).statusCode());
        HttpRequest wrongType = HttpRequest.newBuilder(uri("/api/new"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        assertEquals(415, client.send(wrongType, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void replayAndResumeWorkThroughTheHttpApi() throws Exception {
        String ids = target(get("/api/state")) + "&";
        assertEquals(200, post("/api/action", ids + "version=0&type=FOLD").statusCode());
        assertEquals(200, post("/api/next", ids + "version=1").statusCode());
        String query = "/api/replay?" + ids.substring(0, ids.indexOf('&')) + "&hand=";
        assertEquals(409, get("/api/replay?matchId=other&hand=1").statusCode());
        HttpResponse<String> replay = get(query + "1");
        assertEquals(ids, target(replay) + "&");
        assertEquals(200, replay.statusCode());
        assertTrue(replay.body().contains("\"canResume\":true"));
        assertFalse(replay.body().contains("\"cards\":[\"4d\",\"Th\"]"));
        assertEquals(409, post("/api/resume", ids + "version=2&hand=1&step=0").statusCode());
        var wrong = post("/api/resume", ids.replace("handId=", "handId=x") + "version=2&hand=1&step=4");
        assertEquals(409, wrong.statusCode());
        assertTrue(wrong.body().contains("HAND_CHANGED"));
        HttpResponse<String> resumed = post("/api/resume", ids + "version=2&hand=1&step=4");
        assertEquals(200, resumed.statusCode());
        assertTrue(resumed.body().contains("\"handNumber\":1"));
        assertTrue(resumed.body().contains("\"complete\":false"));
        assertEquals(409, post("/api/resume", ids + "version=2&hand=1&step=4").statusCode());
        assertEquals(405, get("/api/resume").statusCode());
        assertEquals(405, post("/api/replay?hand=1", "").statusCode());
        assertEquals(400, get("/api/replay?hand=x").statusCode());
        assertEquals(409, get(query + "999").statusCode());
    }

    @Test
    void restartAndReplacementCookieNeverRedirectACommand() throws Exception {
        String fold = target(get("/api/state")) + "&version=0&type=FOLD";
        app.close();
        app = new PokerBabyWeb(0);
        for (var response : java.util.List.of(post("/api/action", fold), get("/api/replay?hand=1"))) {
            assertEquals(409, response.statusCode());
            assertTrue(response.body().contains("SESSION_LOST"));
            assertTrue(response.headers().firstValue("Set-Cookie").isEmpty());
        }
        String current = get("/api/state").body();
        var stale = post("/api/action", fold);
        assertEquals(409, stale.statusCode());
        assertTrue(stale.body().contains("MATCH_CHANGED"));
        assertEquals(current, get("/api/state").body());
    }

    @Test
    void concurrentFoldsSettleOnlyOnce() throws Exception {
        String fold = target(get("/api/state")) + "&version=0&type=FOLD";
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.Callable<HttpResponse<String>> send = () -> {
                barrier.await();
                return post("/api/action", fold);
            };
            var first = pool.submit(send);
            var second = pool.submit(send);
            var responses = java.util.List.of(first.get(), second.get());
            assertEquals(1, responses.stream().filter(r -> r.statusCode() == 200).count());
            assertEquals(1, responses.stream().filter(r -> r.statusCode() == 409
                    && r.body().contains("STALE_VERSION")).count());
        }
        String settled = get("/api/state").body();
        assertTrue(settled.contains("\"stacks\":[9950,10050]"));
        assertTrue(settled.contains("\"version\":1"));
    }

    private static String target(HttpResponse<String> response) {
        return "matchId=" + id(response, "matchId") + "&handId=" + id(response, "handId");
    }

    private static String id(HttpResponse<String> response, String name) {
        var matcher = Pattern.compile("\"" + name + "\":\"([^\"]+)\"").matcher(response.body());
        assertTrue(matcher.find(), name);
        return matcher.group(1);
    }

    @Test
    void fullStoreKeepsExistingTableAndRejectsOtherClientsWithoutCookie() throws Exception {
        app.close();
        app = new PokerBabyWeb(0, new SessionStore.Settings(1, Duration.ofMinutes(30), Duration.ofMinutes(1)),
                java.time.Clock.systemUTC(), () -> new GameSession(new java.util.Random(42), new java.util.Random(7)));
        var first = get("/api/state");
        assertTrue(first.body().contains("\"holeCards\":[\"2s\",\"Jh\"]"));
        try (var other = HttpClient.newHttpClient()) {
            var response = other.send(HttpRequest.newBuilder(uri("/api/state")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(503, response.statusCode());
            assertTrue(response.body().contains("SESSION_LIMIT"));
            assertTrue(response.headers().firstValue("Set-Cookie").isEmpty());
        }
        assertEquals(first.body(), get("/api/state").body());
    }

    @Test
    void hostAndOriginAreCheckedBeforeDispatch() throws Exception {
        String local = "localhost:" + app.port();
        assertTrue(rawGet("Host: " + local.toUpperCase(java.util.Locale.ROOT)).contains("200 OK"));
        for (String headers : java.util.List.of("Host: other:" + app.port(), "Host: localhost", "Host: localhost:1",
                "X-Test: no-host", "Host: " + local + ", " + local, "Host: " + local + "\r\nHost: " + local)) {
            String response = rawGet(headers);
            assertTrue(response.startsWith("HTTP/1.1 403"), response);
            assertTrue(response.contains("INVALID_HOST"), headers);
        }
        var request = HttpRequest.newBuilder(uri("/api/action")).header("Sec-Fetch-Site", "cross-site")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        assertError(client.send(request, HttpResponse.BodyHandlers.ofString()), 403, "INVALID_ORIGIN");
        var state = get("/api/state");
        String command = target(state) + "&version=0&type=FOLD";
        for (String invalid : java.util.List.of(uri("") + ":80", "http://" + local, "http://127.0.0.1", "null")) {
            assertError(postWithOrigin(command, invalid), 403, "INVALID_ORIGIN");
        }
        assertEquals(state.body(), get("/api/state").body());
        assertEquals(200, postWithOrigin(command, uri("").toString()).statusCode());
    }

    private HttpResponse<String> postWithOrigin(String body, String origin) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(uri("/api/action")).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Origin", origin)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String rawGet(String headers) throws IOException {
        try (var socket = new java.net.Socket("127.0.0.1", app.port())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("GET /api/state HTTP/1.1\r\n" + headers
                    + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    void rejectsMalformedFieldsAndPreservesStateAtBothSizeLimits() throws Exception {
        var state = get("/api/state");
        String fields = target(state) + "&version=0";
        for (String invalid : java.util.List.of("version=0&type=FOLD", fields + "&type=FOLD&version=0",
                fields + "&type=FOLD&%74ype=CHECK", fields + "&type=BET", fields + "&type=FOLD&to=10",
                fields + "&type=RAISE&to=9223372036854775808", fields + "&type=%FF",
                fields + "&type=FOLD&bad", fields + "&type=%x")) {
            assertError(post("/api/action", invalid), 400, "INVALID_REQUEST");
        }
        String padded = fields + "&type=RAISE&to=199&extra=";
        padded += "x".repeat(4096 - padded.length());
        assertError(post("/api/action", padded), 400, "INVALID_ACTION");
        assertError(post("/api/action", padded + "x"), 413, "BODY_TOO_LARGE");
        assertError(post("/api/resume", fields + "&hand=1&step=999"), 400, "INVALID_REQUEST");
        assertError(post("/api/resume", fields + "&hand=1&step=0"), 409, "RESUME_UNAVAILABLE");
        assertError(post("/api/next", fields), 409, "STATE_CONFLICT");
        assertError(get("/api/replay?matchId=" + id(state, "matchId") + "&hand=999"), 409, "HAND_UNAVAILABLE");
        assertError(get("/api/missing"), 404, "NOT_FOUND");
        var wrongMethod = get("/api/action");
        assertError(wrongMethod, 405, "METHOD_NOT_ALLOWED");
        assertEquals("POST", wrongMethod.headers().firstValue("Allow").orElseThrow());
        var request = HttpRequest.newBuilder(uri("/api/action"))
                .header("Content-Type", "application/x-www-form-urlencoded; charset=windows-1251")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        assertError(client.send(request, HttpResponse.BodyHandlers.ofString()), 415, "UNSUPPORTED_MEDIA");
        assertEquals(state.body(), get("/api/state").body());
    }

    @Test
    void internalFailuresDoNotLeakServerDetailsOrReserveTheLastSlot() throws Exception {
        app.close();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        app = new PokerBabyWeb(0, new SessionStore.Settings(1, Duration.ofMinutes(30), Duration.ofMinutes(1)),
                java.time.Clock.systemUTC(), () -> {
                    if (calls.getAndIncrement() == 0) throw new IllegalStateException("private details");
                    return new GameSession(new java.util.Random(42), new java.util.Random(7));
                });
        var error = get("/api/state");
        assertError(error, 500, "INTERNAL_ERROR");
        assertFalse(error.body().contains("private details"));
        assertEquals(200, get("/api/state").statusCode());
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertEquals(status, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"code\":\"" + code + "\""), response.body());
        assertTrue(response.body().contains("\"error\":\""));
        assertTrue(response.headers().firstValue("Set-Cookie").isEmpty());
    }

    @Test
    void seededFoldAndReturnToFirstDecisionOverHttp() throws Exception {
        app.close();
        app = new PokerBabyWeb(0, SessionStore.Settings.configured(), java.time.Clock.systemUTC(),
                () -> new GameSession(new java.util.Random(42), new java.util.Random(7)));
        var initial = get("/api/state");
        for (String field : java.util.List.of("\"version\":0", "\"handNumber\":1", "\"holeCards\":[\"2s\",\"Jh\"]",
                "\"stacks\":[9950,9900]", "\"pot\":150", "\"callAmount\":50", "\"min\":200")) {
            assertTrue(initial.body().contains(field), field);
        }
        String action = target(initial) + "&version=0&type=";
        assertError(post("/api/action", action + "RAISE&to=199"), 400, "INVALID_ACTION");
        assertEquals(initial.body(), get("/api/state").body());
        var folded = post("/api/action", action + "FOLD");
        assertEquals(200, folded.statusCode());
        for (String field : java.util.List.of("\"version\":1", "\"stacks\":[9950,10050]", "\"pot\":0",
                "\"type\":\"return_uncalled\"", "\"type\":\"payout\"", "\"opponentCards\":[]")) {
            assertTrue(folded.body().contains(field), field);
        }
        var replay = get("/api/replay?hand=1&matchId=" + id(initial, "matchId"));
        assertEquals(200, replay.statusCode());
        assertEquals(target(initial), target(replay));
        assertEquals(8, Pattern.compile("\"prefixEnd\":").matcher(replay.body()).results().count());
        assertEquals(1, Pattern.compile("\"canResume\":true").matcher(replay.body()).results().count());
        assertTrue(replay.body().contains("\"type\":\"deal_hidden\""));
        assertFalse(replay.body().contains("\"4d\""));
        String resume = target(replay) + "&version=1&hand=1&step=4";
        var restored = post("/api/resume", resume);
        assertEquals(200, restored.statusCode());
        assertEquals(initial.body().replace("\"version\":0", "\"version\":2"), restored.body());
        assertError(post("/api/resume", resume), 409, "STALE_VERSION");
        assertEquals(restored.body(), get("/api/state").body());
    }

    @Test
    void exactReplayVersionsAcrossTwoTabs() throws Exception {
        String ids = target(get("/api/state")) + "&";
        assertEquals(200, post("/api/action", ids + "version=0&type=FOLD").statusCode());
        assertEquals(200, post("/api/resume", ids + "version=1&hand=1&step=4").statusCode());
        var tabA = get("/api/state");
        assertTrue(tabA.body().contains("\"version\":2"));
        assertEquals(200, post("/api/action", ids + "version=2&type=FOLD").statusCode());
        String query = "/api/replay?hand=1&matchId=" + id(tabA, "matchId");
        var replay = get(query);
        assertTrue(replay.body().contains("\"version\":3"));
        String resume = target(replay) + "&version=3&hand=1&step=4";
        var restored = post("/api/resume", resume);
        assertEquals(200, restored.statusCode());
        assertTrue(restored.body().contains("\"version\":4"));
        assertTrue(restored.body().contains("\"pot\":150"));
        assertError(post("/api/resume", resume), 409, "STALE_VERSION");
        assertEquals(restored.body(), get("/api/state").body());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + app.port() + path);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return get(client, path);
    }

    private HttpResponse<String> get(HttpClient caller, String path) throws IOException, InterruptedException {
        return caller.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws IOException, InterruptedException {
        return post(client, path, body);
    }

    private HttpResponse<String> post(HttpClient caller, String path, String body) throws IOException, InterruptedException {
        return caller.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
