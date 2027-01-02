package com.teamfourpixels.deepreaderbackend.adapter.out.translate;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.teamfourpixels.deepreaderbackend.domain.exception.ExternalProviderException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderTimeoutException;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationRequestDomain;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.ResilienceConfig;
import com.teamfourpixels.deepreaderbackend.infrastructure.metrics.DeepReaderMetrics;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
class DeepLTranslationAdapterTest {
    private static final String CANARY = "PRIVATE-DEEPL-RESULT-0197";
    private static final String VALID = "{\"translations\":[{\"text\":\"часы били тринадцать\",\"detected_source_language\":\"EN\"}]}";
    private final CircuitBreaker breaker = new ResilienceConfig().deepLCircuitBreaker();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final TranslationRequestDomain request = new TranslationRequestDomain("clocks & + тринадцать", null, "ru");
    private final java.util.List<DeepLTranslationAdapter> clients = new java.util.ArrayList<>();

    @AfterEach
    void closeClients() { clients.forEach(DeepLTranslationAdapter::close); }

    @Test
    void realHttpSuccessValidatesBeforeMetricsAndPreservesDetectedLanguage() throws Exception {
        try (var stub = new Stub()) {
            var form = new AtomicReference<String>();
            var auth = new AtomicReference<String>();
            stub.start(exchange -> {
                form.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                assertThat(exchange.getRequestMethod()).isEqualTo("POST");
                assertThat(exchange.getRequestURI().getPath()).isEqualTo("/v2/translate");
                assertThat(exchange.getRequestHeaders().getFirst("Content-Type")).isEqualTo("application/x-www-form-urlencoded");
                send(exchange, 200, VALID);
            });
            var response = adapter(stub, Duration.ofSeconds(2)).translate(request).response();
            assertThat(response.translatedText()).isEqualTo("часы били тринадцать");
            assertThat(response.sourceLanguage()).isEqualTo("EN");
            assertThat(response.targetLanguage()).isEqualTo("ru");
            assertThat(response.cached()).isFalse();
            assertThat(form.get()).contains("text=clocks+%26+%2B+", "target_lang=RU").doesNotContain("source_lang");
            assertThat(auth.get()).isEqualTo("DeepL-Auth-Key dummy:fx");
            assertThat(stub.calls.get()).isEqualTo(1);
            assertOutcome("ok", null);
            assertThat(breaker.getMetrics().getNumberOfSuccessfulCalls()).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{}", "{", "[]", "{\"translations\":null}",
            "{\"translations\":[]}", "{\"translations\":[null]}", "{\"translations\":[{}]}",
            "{\"translations\":[{\"text\":null}]}", "{\"translations\":[{\"text\":\"\"}]}",
            "{\"translations\":[{\"text\":\"   \"}]}", "{\"translations\":[{\"text\":1}]}",
            "{\"translations\":[{\"text\":true}]}", "{\"translations\":[{\"text\":\"ok\",\"text\":\"duplicate\"}]}",
            "{\"translations\":[{\"text\":\"ok\"}]}{}", "{\"translations\":[{\"text\":\"ok\",\"detected_source_language\":false}]}"})
    void invalidResultsAre502ClassFailuresWithExactlyOneFailedMetric(String body) throws Exception {
        try (var stub = new Stub()) {
            stub.start(exchange -> send(exchange, 200, body));
            assertThatThrownBy(() -> adapter(stub, Duration.ofSeconds(2)).translate(request))
                    .isInstanceOf(ExternalProviderException.class).hasNoCause();
            assertThat(stub.calls.get()).isEqualTo(1);
            assertOutcome("error", "TRANSLATION_FAILED");
            assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 422, 429, 500, 502, 503, 504})
    void statusesHaveNoRetryAndPermanent4xxDoNotCountAgainstBreaker(int status, CapturedOutput output) throws Exception {
        try (var stub = new Stub()) {
            stub.start(exchange -> send(exchange, status, CANARY));
            assertThatThrownBy(() -> adapter(stub, Duration.ofSeconds(2)).translate(request))
                    .isInstanceOf(status == 504 ? ProviderTimeoutException.class : ExternalProviderException.class)
                    .hasMessageNotContaining(CANARY).hasNoCause();
            assertThat(stub.calls.get()).isEqualTo(1);
            assertOutcome("error", status == 504 ? "EXTERNAL_PROVIDER_TIMEOUT" : "TRANSLATION_FAILED");
            assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isEqualTo(status == 429 || status >= 500 ? 1 : 0);
            assertThat(output.getAll()).doesNotContain(CANARY);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void singleDeadlineIncludesDelayedHeadersAndBody(boolean headersFirst) throws Exception {
        var release = new CountDownLatch(1);
        try (var stub = new Stub()) {
            stub.start(exchange -> {
                if (headersFirst) {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('{');
                    exchange.getResponseBody().flush();
                }
                await(release);
            });
            try {
                assertThatThrownBy(() -> adapter(stub, Duration.ofMillis(400)).translate(request))
                        .isInstanceOf(ProviderTimeoutException.class);
                assertThat(stub.calls.get()).isEqualTo(1);
                assertOutcome("error", "EXTERNAL_PROVIDER_TIMEOUT");
            } finally { release.countDown(); }
        }
    }

    @Test
    void tricklingBodyCannotExtendDeadline() throws Exception {
        try (var stub = new Stub()) {
            stub.start(exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 0);
                for (int i = 0; i < 20; i++) {
                    exchange.getResponseBody().write(' ');
                    exchange.getResponseBody().flush();
                    try { Thread.sleep(100); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
                }
                exchange.getResponseBody().write(VALID.getBytes(StandardCharsets.UTF_8));
            });
            long start = System.nanoTime();
            assertThatThrownBy(() -> adapter(stub, Duration.ofMillis(500)).translate(request))
                    .isInstanceOf(ProviderTimeoutException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
            assertThat(stub.calls.get()).isEqualTo(1);
            assertOutcome("error", "EXTERNAL_PROVIDER_TIMEOUT");
        }
    }

    @Test
    void doesNotReissuePostAfterPeerClosesWithoutAnAnswer() throws Exception {
        try (var stub = new Stub()) {
            stub.start(exchange -> {
                exchange.getRequestBody().readAllBytes();
                exchange.close();
            });
            assertThatThrownBy(() -> adapter(stub, Duration.ofSeconds(2)).translate(request))
                    .isInstanceOf(ExternalProviderException.class);
            assertThat(stub.calls.get()).isEqualTo(1);
            assertOutcome("error", "TRANSLATION_FAILED");
        }
    }

    @Test
    void openBreakerDoesNotPerformHttp() throws Exception {
        try (var stub = new Stub()) {
            stub.start(exchange -> send(exchange, 200, VALID));
            breaker.transitionToOpenState();
            assertThatThrownBy(() -> adapter(stub, Duration.ofSeconds(2)).translate(request)).isInstanceOf(CallNotPermittedException.class);
            assertThat(stub.calls.get()).isZero();
            assertOutcome("error", "TRANSLATION_FAILED");
        }
    }

    @Test
    void absentDetectedLanguageUsesExplicitSourceAndBlankSourceMeansAuto() throws Exception {
        try (var stub = new Stub()) {
            stub.start(exchange -> send(exchange, 200, "{\"translations\":[{\"text\":\"valid\"}]}"));
            var adapter = adapter(stub, Duration.ofSeconds(2));
            assertThat(adapter.translate(new TranslationRequestDomain("hello", "En", "ru")).response().sourceLanguage())
                    .isEqualTo("En");
            assertThat(adapter.translate(new TranslationRequestDomain("hello", "  ", "ru")).response().sourceLanguage()).isNull();
            assertThat(stub.calls.get()).isEqualTo(2);
        }
    }

    @Test
    void oversizedSuccessfulBodyIsRejectedWithoutASecondRequest() throws Exception {
        try (var stub = new Stub()) {
            stub.start(exchange -> send(exchange, 200, " ".repeat(800_001)));
            assertThatThrownBy(() -> adapter(stub, Duration.ofSeconds(2)).translate(request)).isInstanceOf(ExternalProviderException.class);
            assertThat(stub.calls.get()).isEqualTo(1);
            assertOutcome("error", "TRANSLATION_FAILED");
        }
    }

    private DeepLTranslationAdapter adapter(Stub stub, Duration deadline) {
        var adapter = new DeepLTranslationAdapter(stub.uri(), "dummy:fx", deadline, breaker, new DeepReaderMetrics(meters), new JsonMapper());
        clients.add(adapter);
        return adapter;
    }

    private void assertOutcome(String status, String error) {
        assertThat(meters.get("ai.provider.latency.seconds").tag("provider", "deepl").tag("status", status).timer().count()).isEqualTo(1);
        assertThat(meters.get("ai.translation.duration.seconds").tag("provider", "deepl").tag("status", status).timer().count()).isEqualTo(1);
        assertThat(meters.find("ai.provider.latency.seconds").tag("status", status.equals("ok") ? "error" : "ok").timer()).isNull();
        if (error != null) assertThat(meters.get("ai.errors.total").tag("error_code", error).tag("provider", "deepl").counter().count()).isEqualTo(1);
        else assertThat(meters.find("ai.errors.total").counter()).isNull();
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(5, TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
    }

    @FunctionalInterface private interface Handler { void handle(HttpExchange exchange) throws IOException; }
    private static final class Stub implements AutoCloseable {
        private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final AtomicInteger calls = new AtomicInteger();
        private Stub() throws IOException {}
        private URI uri() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }
        private void start(Handler handler) {
            server.createContext("/v2/translate", exchange -> {
                calls.incrementAndGet();
                try (exchange) { handler.handle(exchange); } catch (IOException ignored) { }
            });
            server.setExecutor(executor);
            server.start();
        }
        @Override public void close() { server.stop(0); executor.shutdownNow(); }
    }
}
