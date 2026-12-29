package com.xinxi.ecom.payment.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * Tiny HTTP stub for the downstream services: the real Feign clients, the real JSON codec and the
 * real problem+json error decoder of ecom-commons are exercised against it, without leaving the
 * loopback interface.
 */
public final class StubServer implements AutoCloseable {

    public static final String JSON = "application/json";
    public static final String PROBLEM_JSON = "application/problem+json";

    private final HttpServer server;
    private final Map<String, Deque<Response>> routes = new ConcurrentHashMap<>();
    private final Map<String, Response> lastResponses = new ConcurrentHashMap<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();

    public StubServer() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot start the stub server", e);
        }
        server.createContext("/", this::handle);
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * Queues one answer for the next call of the route; the last answer of a route is repeated.
     * {@code pathTemplate} may contain {@code {name}} segments.
     */
    public StubServer on(String method, String pathTemplate, int status, String body) {
        return enqueue(method, pathTemplate, new Response(status, JSON, body, false));
    }

    public StubServer onProblem(String method, String pathTemplate, int status, String code, String detail) {
        return enqueue(method, pathTemplate, new Response(status, PROBLEM_JSON, problem(status, code, detail), false));
    }

    /**
     * Replaces the answers of a route that was already stubbed.
     */
    public StubServer set(String method, String pathTemplate, int status, String body) {
        String routeKey = key(method, pathTemplate);
        routes.remove(routeKey);
        lastResponses.remove(routeKey);
        return enqueue(method, pathTemplate, new Response(status, JSON, body, false));
    }

    /**
     * The next call is answered by closing the connection without a response, which the client sees
     * as an I/O failure.
     */
    public StubServer drop(String method, String pathTemplate) {
        return enqueue(method, pathTemplate, new Response(0, null, null, true));
    }

    public List<Request> requests(String method, String pathTemplate) {
        String upper = method.toUpperCase(Locale.ROOT);
        return requests.stream().filter(request -> request.method().equals(upper) && matches(pathTemplate, request.path()))
                .toList();
    }

    public int requestCount(String method, String pathTemplate) {
        return requests(method, pathTemplate).size();
    }

    public void reset() {
        routes.clear();
        lastResponses.clear();
        requests.clear();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public static String problem(int status, String code, String detail) {
        return "{\"type\":\"https://ecom.xinxi.space/problems/" + code + "\",\"title\":\"" + code
                + "\",\"status\":" + status + ",\"detail\":\"" + detail + "\",\"code\":\"" + code + "\"}";
    }

    private StubServer enqueue(String method, String pathTemplate, Response response) {
        routes.computeIfAbsent(key(method, pathTemplate), k -> new ConcurrentLinkedDeque<>()).add(response);
        return this;
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(new Request(method, path, body, exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("X-Request-Id")));

        Response response = route(method, path);
        if (response == null) {
            response = new Response(404, PROBLEM_JSON, problem(404, "NOT_STUBBED", "No stub for " + method + " " + path),
                    false);
        }
        if (response.drop()) {
            exchange.close();
            return;
        }
        byte[] bytes = response.body() == null ? new byte[0] : response.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", response.contentType());
        if (bytes.length == 0) {
            exchange.sendResponseHeaders(response.status(), -1);
        } else {
            exchange.sendResponseHeaders(response.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
        exchange.close();
    }

    private Response route(String method, String path) {
        Response exact = next(key(method, path));
        if (exact != null) {
            return exact;
        }
        for (String routeKey : routes.keySet()) {
            int space = routeKey.indexOf(' ');
            if (routeKey.substring(0, space).equals(method) && matches(routeKey.substring(space + 1), path)) {
                Response response = next(routeKey);
                if (response != null) {
                    return response;
                }
            }
        }
        return null;
    }

    private Response next(String routeKey) {
        Deque<Response> queue = routes.get(routeKey);
        if (queue == null) {
            return null;
        }
        Response response = queue.poll();
        if (response != null) {
            lastResponses.put(routeKey, response);
            return response;
        }
        return lastResponses.get(routeKey);
    }

    private static String key(String method, String pathTemplate) {
        return method.toUpperCase(Locale.ROOT) + " " + pathTemplate;
    }

    private static boolean matches(String pathTemplate, String path) {
        if (pathTemplate.indexOf('{') < 0) {
            return pathTemplate.equals(path);
        }
        StringBuilder regex = new StringBuilder("^");
        int index = 0;
        java.util.regex.Matcher matcher = Pattern.compile("\\{[^/]+}").matcher(pathTemplate);
        while (matcher.find()) {
            regex.append(Pattern.quote(pathTemplate.substring(index, matcher.start()))).append("[^/]+");
            index = matcher.end();
        }
        regex.append(Pattern.quote(pathTemplate.substring(index))).append("$");
        return Pattern.compile(regex.toString()).matcher(path).matches();
    }

    private record Response(int status, String contentType, String body, boolean drop) {
    }

    public record Request(String method, String path, String body, String authorization, String requestId) {
    }
}
