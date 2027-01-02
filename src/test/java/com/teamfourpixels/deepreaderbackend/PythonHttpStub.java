package com.teamfourpixels.deepreaderbackend;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

final class PythonHttpStub implements AutoCloseable {
    private static final JsonMapper MAPPER = new JsonMapper();
    private final HttpServer server;
    final AtomicInteger calls = new AtomicInteger();

    PythonHttpStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void start(Handler handler) {
        server.createContext("/internal/v1/generate", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                handler.handle(exchange, MAPPER.readTree(exchange.getRequestBody()));
            }
        });
        server.start();
    }

    static void send(HttpExchange exchange, int status, String response) throws IOException {
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    static String envelope(JsonNode request, String content, boolean usage) {
        var payload = MAPPER.createObjectNode()
                .put("request_id", request.path("request_id").asString())
                .put("model", "stub")
                .put("finish_reason", "stop")
                .put("content", content);
        if (usage) {
            payload.putObject("usage").put("prompt_tokens", 20).put("completion_tokens", 10).put("total_tokens", 30);
        }
        return MAPPER.writeValueAsString(payload);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    interface Handler {
        void handle(HttpExchange exchange, JsonNode request) throws IOException;
    }
}
