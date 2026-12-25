package io.pokerbaby.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.engine.IllegalActionException;

import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/** Local HTTP entry point for the playable browser demo. */
public final class PokerBabyWeb implements AutoCloseable {
    private static final int DEFAULT_PORT = 8091;
    private static final int MAX_BODY = 4096;
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final SessionStore sessions;

    PokerBabyWeb(int port) throws IOException {
        this(port, SessionStore.Settings.configured(), Clock.systemUTC(),
                () -> new GameSession(new SecureRandom(), new SecureRandom()));
    }

    /**
     * Starts a loopback server with a server-selected opponent per session.
     * The selected factory creates a new player at the start of each match.
     * @param port local port, or zero to let the OS choose
     * @param opponents supplies a factory when a new browser session opens
     * @throws IOException if the port cannot be opened
     */
    public PokerBabyWeb(int port, Supplier<? extends AgentFactory> opponents) throws IOException {
        this(port, SessionStore.Settings.configured(), Clock.systemUTC(), sessionFactory(opponents));
    }

    private static Supplier<GameSession> sessionFactory(Supplier<? extends AgentFactory> opponents) {
        Objects.requireNonNull(opponents, "opponents");
        return () -> {
            AgentFactory factory;
            try {
                factory = opponents.get();
            } catch (RuntimeException failure) {
                throw new IllegalStateException("Could not select opponent", failure);
            }
            return new GameSession(new SecureRandom(), new SecureRandom(), factory);
        };
    }

    PokerBabyWeb(int port, SessionStore.Settings settings, Clock clock,
                 Supplier<GameSession> factory) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        sessions = new SessionStore(clock, settings, factory);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    /**
     * Starts the local table and waits until the process is stopped.
     * @param args optional port. Without arguments, try 8091 and fall back to a free port.
     * @throws IOException if the port cannot be opened
     * @throws InterruptedException if the main thread is interrupted
     */
    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length > 1) {
            throw new IllegalArgumentException("Usage: PokerBabyWeb [port]");
        }
        PokerBabyWeb app = args.length == 0 ? startDefault() : new PokerBabyWeb(Integer.parseInt(args[0]));
        Runtime.getRuntime().addShutdownHook(new Thread(app::close));
        System.out.println("PokerBaby: http://localhost:" + app.port());
        new java.util.concurrent.CountDownLatch(1).await();
    }

    private static PokerBabyWeb startDefault() throws IOException {
        try {
            return new PokerBabyWeb(DEFAULT_PORT);
        } catch (BindException busy) {
            System.err.println("Port " + DEFAULT_PORT + " unavailable, using a free port.");
            return new PokerBabyWeb(0);
        }
    }

    /**
     * Returns the bound port, including the port assigned for a zero request.
     * @return listening port
     */
    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; style-src 'self'; script-src 'self'; img-src 'self'; "
                            + "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
            String path = exchange.getRequestURI().getPath();
            try {
                if (!validHost(exchange)) {
                    json(exchange, 403, Map.of("code", "INVALID_HOST", "error", "Откройте стол по локальному адресу."));
                } else if (path.startsWith("/api/")) {
                    api(exchange, path);
                } else {
                    asset(exchange, path);
                }
            } catch (SessionStore.Full full) {
                json(exchange, 503, Map.of("code", "SESSION_LIMIT", "error", "Все столы заняты. Попробуйте позже."));
            } catch (TableConflict conflict) {
                json(exchange, 409, Map.of("code", conflict.code, "error", conflict.getMessage()));
            } catch (IllegalActionException exception) {
                json(exchange, 400, Map.of("code", "INVALID_ACTION", "error", "Недопустимый ход или размер ставки."));
            } catch (IllegalArgumentException exception) {
                json(exchange, 400, Map.of("code", "INVALID_REQUEST", "error", "Проверьте параметры запроса."));
            } catch (RuntimeException exception) {
                json(exchange, 500, Map.of("code", "INTERNAL_ERROR", "error", "Не удалось открыть стол. Обновите его позже."));
            }
        }
    }

    private void api(HttpExchange exchange, String path) throws IOException {
        boolean reading = path.equals("/api/state") || path.equals("/api/replay");
        if (!reading && !Arrays.asList("/api/new", "/api/next", "/api/action", "/api/resume").contains(path)) {
            json(exchange, 404, Map.of("code", "NOT_FOUND", "error", "Такой команды нет."));
            return;
        }
        String requiredMethod = reading ? "GET" : "POST";
        if (!exchange.getRequestMethod().equals(requiredMethod)) {
            exchange.getResponseHeaders().set("Allow", requiredMethod);
            json(exchange, 405, Map.of("code", "METHOD_NOT_ALLOWED", "error", "Метод не поддерживается."));
            return;
        }
        if (!reading && !sameOrigin(exchange)) {
            json(exchange, 403, Map.of("code", "INVALID_ORIGIN", "error", "Откройте стол по локальному адресу."));
            return;
        }
        Map<String, String> fields = Map.of();
        if (!reading) {
            if (!validFormType(exchange)) {
                json(exchange, 415, Map.of("code", "UNSUPPORTED_MEDIA", "error", "Ожидается форма в UTF-8."));
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
            if (body.length > MAX_BODY) {
                json(exchange, 413, Map.of("code", "BODY_TOO_LARGE", "error", "Слишком большой запрос."));
                return;
            }
            fields = form(new String(body, StandardCharsets.UTF_8));
        }
        try (var lease = sessions.acquire(cookie(exchange), path.equals("/api/state"))) {
            GameSession session = lease.session();
            Object response;
            if (path.equals("/api/replay")) {
                Map<String, String> query = form(Objects.requireNonNullElse(exchange.getRequestURI().getRawQuery(), ""));
                response = session.replay(query.get("matchId"), Long.parseLong(query.getOrDefault("hand", "")));
            } else {
                response = reading ? session.state() : session.command(path.substring(5), fields);
            }
            if (lease.newCookie() != null) {
                exchange.getResponseHeaders().add("Set-Cookie",
                        "pokerbaby=" + lease.newCookie() + "; Path=/; HttpOnly; SameSite=Strict");
            }
            json(exchange, 200, response);
            lease.succeeded();
        }
    }

    private static String cookie(HttpExchange exchange) {
        String cookie = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookie != null) {
            for (String part : cookie.split(";")) {
                String[] pair = part.trim().split("=", 2);
                if (pair.length == 2 && pair[0].equals("pokerbaby")) return pair[1];
            }
        }
        return null;
    }

    private boolean validHost(HttpExchange exchange) {
        List<String> hosts = exchange.getRequestHeaders().get("Host");
        if (hosts == null || hosts.size() != 1) return false;
        String host = hosts.getFirst().toLowerCase(Locale.ROOT);
        for (String local : List.of("127.0.0.1", "localhost")) {
            if (host.equals(local + ":" + port()) || port() == 80 && host.equals(local)) return true;
        }
        return false;
    }

    private static boolean sameOrigin(HttpExchange exchange) {
        var headers = exchange.getRequestHeaders();
        if (headers.getOrDefault("Sec-Fetch-Site", List.of()).stream().anyMatch("cross-site"::equalsIgnoreCase)) {
            return false;
        }
        List<String> origins = headers.get("Origin");
        if (origins == null) return true;
        if (origins.size() != 1) return false;
        String host = headers.getFirst("Host");
        String expected = "http://" + host;
        if (origins.getFirst().equalsIgnoreCase(expected)) return true;
        // Only a valid Host on the default port may omit or add the port.
        String alternate = host.endsWith(":80") ? expected.substring(0, expected.length() - 3)
                : host.indexOf(':') < 0 ? expected + ":80" : null;
        return origins.getFirst().equalsIgnoreCase(alternate);
    }

    private static boolean validFormType(HttpExchange exchange) {
        var types = exchange.getRequestHeaders().get("Content-Type");
        return types != null && types.size() == 1 && types.getFirst().matches(
                "(?i)application/x-www-form-urlencoded\\s*(;\\s*charset\\s*=\\s*(utf-8|\"utf-8\")\\s*)?");
    }

    private static String decode(String encoded) {
        String value = URLDecoder.decode(encoded, StandardCharsets.UTF_8);
        if (value.indexOf('\uFFFD') >= 0) throw new IllegalArgumentException("Invalid UTF-8");
        return value;
    }

    private static Map<String, String> form(String body) {
        Map<String, String> fields = new HashMap<>();
        for (String part : body.split("&", -1)) {
            String[] pair = part.split("=", 2);
            if (pair.length != 2 || pair[0].isEmpty()) throw new IllegalArgumentException("Invalid field");
            if (fields.putIfAbsent(decode(pair[0]), decode(pair[1])) != null) {
                throw new IllegalArgumentException("Duplicate field");
            }
        }
        return fields;
    }

    private static void asset(HttpExchange exchange, String path) throws IOException {
        if (!exchange.getRequestMethod().equals("GET")) {
            exchange.getResponseHeaders().set("Allow", "GET");
            json(exchange, 405, Map.of("code", "METHOD_NOT_ALLOWED", "error", "Метод не поддерживается."));
            return;
        }
        String resource = switch (path) {
            case "/", "/index.html" -> "index.html";
            case "/app.js" -> "app.js";
            case "/style.css" -> "style.css";
            case "/favicon.svg" -> "favicon.svg";
            default -> null;
        };
        if (resource == null) {
            json(exchange, 404, Map.of("code", "NOT_FOUND", "error", "Страница не найдена."));
            return;
        }
        String type = switch (resource.substring(resource.lastIndexOf('.'))) {
            case ".html" -> "text/html; charset=utf-8";
            case ".css" -> "text/css; charset=utf-8";
            case ".svg" -> "image/svg+xml";
            default -> "text/javascript; charset=utf-8";
        };
        try (var input = PokerBabyWeb.class.getResourceAsStream("/web/" + resource)) {
            if (input == null) {
                throw new IOException("Missing bundled resource: " + resource);
            }
            send(exchange, 200, type, input.readAllBytes());
        }
    }

    private static void json(HttpExchange exchange, int status, Object value) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", Json.encode(value).getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    /** Stops the HTTP listener and its request executor. */
    @Override
    public void close() {
        server.stop(0);
        executor.close();
        sessions.close();
    }
}
