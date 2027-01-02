package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.adapter.out.llm.MockLlmAdapter;
import com.teamfourpixels.deepreaderbackend.adapter.out.llm.PythonAiLlmAdapter;
import com.teamfourpixels.deepreaderbackend.adapter.out.translate.MockTranslationAdapter;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort;
import com.teamfourpixels.deepreaderbackend.port.out.TranslationPort;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.ai.llm.provider=python",
        "app.ai.python.model-version=stub-v1",
        "app.ai.python.deadline=1s",
        "spring.datasource.url=jdbc:h2:mem:python_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
@ExtendWith(OutputCaptureExtension.class)
class PythonExplainIntegrationTest {
    private static final String GOOD = "PRIVATE-GOOD-ddc7";
    private static final String BAD = "PRIVATE-BAD-88d2";
    private static final String UPSTREAM_ERROR = "PRIVATE-UPSTREAM-991b";
    private static final String LATE = "PRIVATE-LATE-746b";
    private static final java.util.concurrent.CountDownLatch RELEASE = new java.util.concurrent.CountDownLatch(1);
    private static final java.util.concurrent.CountDownLatch FINISHED = new java.util.concurrent.CountDownLatch(1);
    private static final String[] CONTEXT_MARKERS = {"PRIVATE-SENTENCE-a132", "PRIVATE-BEFORE-b231", "PRIVATE-AFTER-c321", "PRIVATE-PARA-d123", "PRIVATE-CHAPTER-e213"};
    private static final String TRACE = "abc123abc123abc1";
    private static final PythonHttpStub STUB = startStub();

    @Autowired private ApplicationContext context;
    @Autowired private io.micrometer.core.instrument.MeterRegistry meters;
    @LocalServerPort private int port;
    private final JsonMapper mapper = new JsonMapper();

    @DynamicPropertySource
    static void endpoint(DynamicPropertyRegistry registry) {
        registry.add("app.ai.python.base-url", STUB::url);
    }

    @AfterAll
    static void stop() {
        STUB.close();
    }

    @Test
    void validatesGeneratesAndHitsCache(CapturedOutput output) throws Exception {
        assertThat(context.getBean(LlmPort.class)).isInstanceOf(PythonAiLlmAdapter.class);
        assertThat(context.getBeansOfType(MockLlmAdapter.class)).isEmpty();
        assertThat(context.getBean(TranslationPort.class)).isInstanceOf(MockTranslationAdapter.class);
        int calls = STUB.calls.get();
        var first = explain(request(GOOD));
        assertThat(first.statusCode()).isEqualTo(200);
        JsonNode payload = mapper.readTree(first.body());
        assertThat(payload.path("selected_text").asString()).isEqualTo(GOOD);
        assertThat(payload.path("phenomenon_type").asString()).isEqualTo("idiom");
        assertThat(payload.path("cached").asBoolean()).isFalse();
        assertThat(payload.path("contextual_meaning").asString()).isEqualTo("Meaning");
        assertThat(payload.path("explanation").asString()).isEqualTo("Explanation");
        assertThat(payload.path("stylistic_coloring").asString()).isEqualTo("informal");
        assertThat(payload.path("spoiler_alert").isBoolean()).isTrue();
        assertThat(payload.path("spoiler_alert").asBoolean()).isFalse();
        assertThat(payload.has("request_id")).isFalse();
        assertThat(payload.path("processing_time_ms").isIntegralNumber()).isTrue();
        var second = explain(request(GOOD));
        assertThat(second.statusCode()).isEqualTo(200);
        var cached = mapper.readTree(second.body());
        assertThat(cached.path("cached").asBoolean()).isTrue();
        for (String field : java.util.List.of("selected_text", "contextual_meaning", "phenomenon_type", "explanation", "stylistic_coloring", "spoiler_alert")) {
            assertThat(cached.path(field)).isEqualTo(payload.path(field));
        }
        assertThat(STUB.calls.get() - calls).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain(GOOD, "Explanation").doesNotContain(CONTEXT_MARKERS);
    }

    @Test
    void invalidResultAndInvalidRequestAreSafe(CapturedOutput output) throws Exception {
        int calls = STUB.calls.get();
        for (int i = 0; i < 2; i++) {
            var response = explain(request(BAD));
            assertThat(response.statusCode()).isEqualTo(422);
            assertThat(mapper.readTree(response.body()).path("error_code").asString()).isEqualTo("EMPTY_AI_RESPONSE");
            assertThat(mapper.readTree(response.body()).path("trace_id").asString()).isEqualTo(TRACE);
            assertThat(response.headers().firstValue("X-Trace-Id")).contains(TRACE);
            assertThat(response.body()).doesNotContain(BAD);
        }
        assertThat(STUB.calls.get() - calls).isEqualTo(2);
        var invalid = explain(request(7));
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(mapper.readTree(invalid.body()).path("error_code").asString()).isEqualTo("INVALID_INPUT");
        assertThat(STUB.calls.get() - calls).isEqualTo(2);
        assertThat(output.getAll()).doesNotContain(BAD).doesNotContain(CONTEXT_MARKERS);
        assertThat(invalid.body()).doesNotContain(CONTEXT_MARKERS);
    }

    @Test
    void hidesUserTextEchoedByProviderError(CapturedOutput output) throws Exception {
        var response = explain(request(UPSTREAM_ERROR));
        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(mapper.readTree(response.body()).path("error_code").asString()).isEqualTo("LLM_PROVIDER_ERROR");
        assertThat(response.body()).doesNotContain(UPSTREAM_ERROR);
        assertThat(output.getAll()).doesNotContain(UPSTREAM_ERROR);
    }

    @Test
    void deadlineReturnsPublic504AndLateResponseNeverPopulatesCache(CapturedOutput output) throws Exception {
        int calls = STUB.calls.get();
        double errorsBefore = timeoutErrors();
        try {
            var response = explain(request(LATE));
            assertThat(response.statusCode()).isEqualTo(504);
            var error = mapper.readTree(response.body());
            assertThat(error.path("error_code").asString()).isEqualTo("EXTERNAL_PROVIDER_TIMEOUT");
            assertThat(error.path("message").asString()).isNotBlank();
            assertThat(error.path("timestamp").asString()).isNotBlank();
            assertThat(error.path("trace_id").asString()).isEqualTo(TRACE);
            assertThat(response.body()).doesNotContain(LATE).doesNotContain(CONTEXT_MARKERS);
        } finally {
            RELEASE.countDown();
        }
        assertThat(timeoutErrors() - errorsBefore).isEqualTo(1);
        assertThat(meters.get("ai.llm.duration.seconds").tag("provider", "python").tag("model", "stub-v1")
                .tag("status", "error").timer().count()).isGreaterThanOrEqualTo(1);
        assertThat(FINISHED.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var next = explain(request(LATE));
        assertThat(next.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(next.body()).path("cached").asBoolean()).isFalse();
        assertThat(STUB.calls.get() - calls).isEqualTo(2);
        assertThat(output.getAll()).doesNotContain(LATE).doesNotContain(CONTEXT_MARKERS);
    }

    private double timeoutErrors() {
        var counter = meters.find("ai.errors.total").tag("provider", "python")
                .tag("error_code", "EXTERNAL_PROVIDER_TIMEOUT").counter();
        return counter == null ? 0 : counter.count();
    }

    private String request(Object text) {
        return mapper.writeValueAsString(Map.of("book_id", "stub-book", "selected_text", text,
                "current_sentence", CONTEXT_MARKERS[0] + " " + text, "target_language", "ru", "surrounding_context",
                Map.of("sentences_before", java.util.List.of(CONTEXT_MARKERS[1]), "sentences_after", java.util.List.of(CONTEXT_MARKERS[2]),
                        "paragraph", CONTEXT_MARKERS[3], "chapter_context", CONTEXT_MARKERS[4])));
    }

    private HttpResponse<String> explain(String request) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/explain"))
                            .header("X-Trace-Id", TRACE).header("Content-Type", "application/json")
                            .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString(request)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private static PythonHttpStub startStub() {
        try {
            var stub = new PythonHttpStub();
            stub.start((exchange, request) -> {
                String prompt = request.path("messages").get(1).path("content").asString();
                if (prompt.contains(LATE)) {
                    try {
                        if (!RELEASE.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("Test release timed out");
                        PythonHttpStub.send(exchange, 200, PythonHttpStub.envelope(request, ExplainUseCaseTest.VALID, true));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Test interrupted");
                    } finally {
                        FINISHED.countDown();
                    }
                } else if (prompt.contains(UPSTREAM_ERROR)) {
                    PythonHttpStub.send(exchange, 503, UPSTREAM_ERROR);
                } else {
                    String result = prompt.contains(GOOD) ? ExplainUseCaseTest.VALID : BAD;
                    PythonHttpStub.send(exchange, 200, PythonHttpStub.envelope(request, result, true));
                }
            });
            return stub;
        } catch (IOException ex) {
            throw new IllegalStateException("Could not start Python test stub", ex);
        }
    }
}
