package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.adapter.out.llm.PythonAiLlmAdapter;
import com.teamfourpixels.deepreaderbackend.domain.exception.EmptyAiResponseException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ExternalProviderException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderTimeoutException;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.ResilienceConfig;
import com.teamfourpixels.deepreaderbackend.infrastructure.metrics.DeepReaderMetrics;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort.*;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
class PythonAiLlmAdapterTest {
    private static final String CANARY = "PRIVATE-HTTP-TEXT-d666";
    private final Generation generation = new Generation(UUID.randomUUID(),
            List.of(new Message(Role.SYSTEM, "system"), new Message(Role.USER, "Кириллица " + CANARY)), 0.2, 500);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final CircuitBreaker breaker = new ResilienceConfig().pythonAiCircuitBreaker();
    private final java.util.List<PythonAiLlmAdapter> clients = new java.util.ArrayList<>();

    @AfterEach
    void closeClients() { clients.forEach(PythonAiLlmAdapter::close); }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void postsActualEnvelopeAndOnlyMeasuresPresentUsage(boolean usage) throws Exception {
        try (var stub = new PythonHttpStub()) {
            var seen = new AtomicReference<JsonNode>();
            var method = new AtomicReference<String>();
            var path = new AtomicReference<String>();
            var media = new AtomicReference<String>();
            stub.start((exchange, request) -> {
                seen.set(request);
                method.set(exchange.getRequestMethod());
                path.set(exchange.getRequestURI().getPath());
                media.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                PythonHttpStub.send(exchange, 200, PythonHttpStub.envelope(request, ExplainUseCaseTest.VALID, usage));
            });
            assertThat(adapter(stub.url(), Duration.ofSeconds(2)).generate(generation).content()).isEqualTo(ExplainUseCaseTest.VALID);
            assertThat(method.get()).isEqualTo("POST");
            assertThat(path.get()).isEqualTo("/internal/v1/generate");
            assertThat(media.get()).startsWith("application/json");
            var request = seen.get();
            assertThat(request.path("request_id").asString()).isEqualTo(generation.requestId().toString());
            assertThat(request.path("messages").get(0).path("role").asString()).isEqualTo("system");
            assertThat(request.path("messages").get(1).path("role").asString()).isEqualTo("user");
            assertThat(request.path("messages").get(1).path("content").asString()).isEqualTo("Кириллица " + CANARY);
            assertThat(request.path("response_format").asString()).isEqualTo("json");
            assertThat(request.path("temperature").asDouble()).isEqualTo(0.2);
            assertThat(request.path("max_tokens").asInt()).isEqualTo(500);
            assertThat(stub.calls.get()).isEqualTo(1);
            assertThat(meters.find("ai.tokens.consumed.total").counters()).hasSize(usage ? 2 : 0);
            assertThat(meters.find("ai.provider.latency.seconds").tag("provider", "python").timer().count()).isEqualTo(1);
            assertThat(meters.get("ai.llm.duration.seconds").tag("provider", "python").tag("model", "stub-v1")
                    .tag("status", "ok").timer().count()).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 422, 429, 500, 502, 503, 504})
    void mapsStatusWithoutRetryOrLeakingProviderBody(int status, CapturedOutput output) throws Exception {
        try (var stub = new PythonHttpStub()) {
            stub.start((exchange, request) -> PythonHttpStub.send(exchange, status, CANARY));
            assertThatThrownBy(() -> adapter(stub.url(), Duration.ofSeconds(2)).generate(generation))
                    .isInstanceOf(status == 504 ? ProviderTimeoutException.class : ExternalProviderException.class)
                    .hasMessageNotContaining(CANARY).hasNoCause();
            assertThat(stub.calls.get()).isEqualTo(1);
            assertThat(output.getAll()).doesNotContain(CANARY);
            assertThat(meters.get("ai.llm.duration.seconds").tag("provider", "python").tag("model", "stub-v1")
                    .tag("status", "error").timer().count()).isEqualTo(1);
            assertThat(meters.find("ai.llm.duration.seconds").tag("model", "unknown").timer()).isNull();
            assertThat(meters.get("ai.errors.total").tag("provider", "python")
                    .tag("error_code", status == 504 ? "EXTERNAL_PROVIDER_TIMEOUT" : "LLM_PROVIDER_ERROR")
                    .counter().count()).isEqualTo(1);
            assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isEqualTo(status == 429 || status >= 500 ? 1 : 0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "damaged", "mismatch", "length", "negative", "wrong-type", "null-usage", "blank"})
    void rejectsInvalidEnvelopes(String scenario) throws Exception {
        try (var stub = new PythonHttpStub()) {
            stub.start((exchange, request) -> {
                String payload = PythonHttpStub.envelope(request, scenario.equals("blank") ? " " : "{}", true);
                payload = switch (scenario) {
                    case "empty" -> "";
                    case "damaged" -> "{";
                    case "mismatch" -> payload.replace(generation.requestId().toString(), UUID.randomUUID().toString());
                    case "length" -> payload.replace("\"stop\"", "\"length\"");
                    case "negative" -> payload.replace(":20", ":-20");
                    case "wrong-type" -> payload.replace(":20", ":\"20\"");
                    case "null-usage" -> payload.substring(0, payload.indexOf("\"usage\"")) + "\"usage\":null}";
                    default -> payload;
                };
                PythonHttpStub.send(exchange, 200, payload);
            });
            assertThatThrownBy(() -> adapter(stub.url(), Duration.ofSeconds(2)).generate(generation))
                    .isInstanceOf(EmptyAiResponseException.class).hasNoCause();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void detectsRealReadTimeoutAndDoesNotRepeat(boolean writeHeaders) throws Exception {
        var release = new CountDownLatch(1);
        try (var stub = new PythonHttpStub()) {
            stub.start((exchange, request) -> {
                if (writeHeaders) {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, 1);
                    exchange.getResponseBody().flush();
                }
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            try {
                assertThatThrownBy(() -> adapter(stub.url(), Duration.ofMillis(500)).generate(generation))
                        .isInstanceOf(ProviderTimeoutException.class);
                assertThat(stub.calls.get()).isEqualTo(1);
                assertThat(meters.get("ai.errors.total").tag("error_code", "EXTERNAL_PROVIDER_TIMEOUT")
                        .tag("provider", "python").counter().count()).isEqualTo(1);
                assertThat(meters.get("ai.llm.duration.seconds").tag("model", "stub-v1")
                        .tag("status", "error").timer().count()).isEqualTo(1);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void recognizesUnavailableConnectionAndOpenBreaker() throws Exception {
        String url;
        try (var stub = new PythonHttpStub()) {
            url = stub.url();
            stub.start((exchange, request) -> PythonHttpStub.send(exchange, 500, ""));
        }
        var adapter = adapter(url, Duration.ofSeconds(2));
        assertThatThrownBy(() -> adapter.generate(generation)).isInstanceOf(ExternalProviderException.class).hasNoCause();
        breaker.transitionToOpenState();
        assertThatThrownBy(() -> adapter.generate(generation)).isInstanceOf(CallNotPermittedException.class);
    }

    @Test
    void callerInterruptionCancelsWaitingAndPreservesInterruptFlag() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        try (var stub = new PythonHttpStub()) {
            stub.start((exchange, request) -> {
                entered.countDown();
                try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            });
            var adapter = adapter(stub.url(), Duration.ofSeconds(2));
            Thread caller = Thread.ofPlatform().start(() -> {
                try { adapter.generate(generation); } catch (Throwable ex) {
                    failure.set(ex);
                    interrupted.set(Thread.currentThread().isInterrupted());
                }
            });
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                caller.interrupt();
                caller.join(1500);
                assertThat(caller.isAlive()).isFalse();
                assertThat(failure.get()).isInstanceOf(ExternalProviderException.class);
                assertThat(interrupted.get()).isTrue();
                assertThat(stub.calls.get()).isEqualTo(1);
                assertThat(meters.get("ai.provider.latency.seconds").tag("status", "error").timer().count()).isEqualTo(1);
            } finally { caller.interrupt(); release.countDown(); }
        }
    }

    @Test
    void tricklingResponseDoesNotResetTheTotalDeadline() throws Exception {
        try (var stub = new PythonHttpStub()) {
            stub.start((exchange, request) -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 0);
                for (int i = 0; i < 20; i++) {
                    exchange.getResponseBody().write(' ');
                    exchange.getResponseBody().flush();
                    try { Thread.sleep(100); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
                }
                exchange.getResponseBody().write(PythonHttpStub.envelope(request, ExplainUseCaseTest.VALID, true)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            });
            long start = System.nanoTime();
            assertThatThrownBy(() -> adapter(stub.url(), Duration.ofMillis(500)).generate(generation))
                    .isInstanceOf(ProviderTimeoutException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
            assertThat(stub.calls.get()).isEqualTo(1);
            assertThat(meters.get("ai.provider.latency.seconds").tag("status", "error").timer().count()).isEqualTo(1);
            assertThat(meters.find("ai.provider.latency.seconds").tag("status", "ok").timer()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"oversize", "utf8", "duplicate", "trailing", "wrong-media"})
    void rejectsUnsafeTransportWithoutCountingBreakerFailure(String scenario) throws Exception {
        try (var stub = new PythonHttpStub()) {
            stub.start((exchange, request) -> {
                if (scenario.equals("utf8")) {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, 2);
                    exchange.getResponseBody().write(new byte[]{(byte) 0xC3, 0x28});
                } else if (scenario.equals("wrong-media")) {
                    exchange.getResponseHeaders().set("Content-Type", "text/plain");
                    exchange.sendResponseHeaders(200, 2);
                    exchange.getResponseBody().write("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } else {
                    String body = PythonHttpStub.envelope(request, ExplainUseCaseTest.VALID, true);
                    body = switch (scenario) {
                        case "oversize" -> " ".repeat(800_001);
                        case "duplicate" -> body.substring(0, body.length() - 1) + ",\"model\":\"duplicate\"}";
                        case "trailing" -> body + "{}";
                        default -> body;
                    };
                    PythonHttpStub.send(exchange, 200, body);
                }
            });
            assertThatThrownBy(() -> adapter(stub.url(), Duration.ofSeconds(2)).generate(generation))
                    .isInstanceOf(EmptyAiResponseException.class).hasNoCause();
            assertThat(stub.calls.get()).isEqualTo(1);
            assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isZero();
            assertThat(meters.get("ai.errors.total").tag("error_code", "EMPTY_AI_RESPONSE").counter().count()).isEqualTo(1);
        }
    }

    private PythonAiLlmAdapter adapter(String url, Duration timeout) {
        var adapter = new PythonAiLlmAdapter(TestAiSettings.python(url, timeout), breaker, new DeepReaderMetrics(meters),
                new JsonMapper());
        clients.add(adapter);
        return adapter;
    }
}
