package com.teamfourpixels.deepreaderbackend.adapter.out.llm;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.annotation.PreDestroy;
import com.teamfourpixels.deepreaderbackend.adapter.out.http.DeadlineHttpExchange;
import com.teamfourpixels.deepreaderbackend.domain.exception.EmptyAiResponseException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ExternalProviderException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderRequestRejectedException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderTimeoutException;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.AiProperties;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.RestClientConfig;
import com.teamfourpixels.deepreaderbackend.infrastructure.metrics.DeepReaderMetrics;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

@Component
@ConditionalOnProperty(name = "app.ai.llm.provider", havingValue = "python")
public class PythonAiLlmAdapter implements LlmPort, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(PythonAiLlmAdapter.class);
    private static final String PROVIDER = "python";
    private static final int MAX_CONTENT = 65_536;
    private static final int MAX_ENVELOPE_BYTES = 800_000;
    private final HttpClient client;
    private final URI endpoint;
    private final Duration deadline;
    private final CircuitBreaker breaker;
    private final DeepReaderMetrics metrics;
    private final ObjectMapper mapper;
    private final ObjectReader reader;
    private final String modelVersion;

    public PythonAiLlmAdapter(AiProperties properties,
                              @Qualifier("pythonAiCircuitBreaker") CircuitBreaker breaker,
                              DeepReaderMetrics metrics, ObjectMapper mapper) {
        var python = properties.python();
        this.client = RestClientConfig.createClient(python.connectTimeout(), python.deadline());
        this.endpoint = URI.create(python.baseUrl()).resolve("/internal/v1/generate");
        this.deadline = python.deadline();
        this.breaker = breaker;
        this.metrics = metrics;
        this.mapper = mapper;
        this.modelVersion = python.modelVersion();
        this.reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    @PreDestroy
    @Override
    public void close() { client.shutdownNow(); }

    @Override
    public GeneratedContent generate(Generation request) {
        long start = System.nanoTime();
        boolean success = false;
        try {
            var result = breaker.executeSupplier(() -> execute(request));
            success = true;
            return result;
        } catch (ProviderTimeoutException ex) {
            metrics.recordError("EXTERNAL_PROVIDER_TIMEOUT", PROVIDER);
            throw ex;
        } catch (CallNotPermittedException | ExternalProviderException ex) {
            metrics.recordError("LLM_PROVIDER_ERROR", PROVIDER);
            throw ex;
        } catch (EmptyAiResponseException ex) {
            metrics.recordError("EMPTY_AI_RESPONSE", PROVIDER);
            throw ex;
        } finally {
            Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
            metrics.recordProviderDuration(PROVIDER, elapsed, success);
            metrics.recordLlmDuration(PROVIDER, modelVersion, success ? "ok" : "error", elapsed);
        }
    }

    private GeneratedContent execute(Generation request) {
        var clock = new DeadlineHttpExchange(deadline);
        var messages = request.messages().stream()
                .map(message -> new HttpMessage(message.role().name().toLowerCase(Locale.ROOT), message.content()))
                .toList();
        var body = new HttpRequestBody(request.requestId(), messages, request.temperature(), request.maxTokens(), "json");
        try {
            var http = HttpRequest.newBuilder(endpoint).timeout(clock.remaining())
                    .header("Content-Type", "application/json").header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8)).build();
            var response = clock.send(client, http, MAX_ENVELOPE_BYTES);
            int status = response.statusCode();
            if (status == 204) throw invalid();
            if (status != 200) {
                log.warn("Python generation failed: request_id={}, status={}", request.requestId(), status);
                if (status == 504) throw timeout();
                if (status >= 400 && status < 500 && status != 429) throw new ProviderRequestRejectedException(PROVIDER);
                throw unavailable();
            }
            try {
                String type = response.headers().firstValue("Content-Type").orElse("");
                if (!MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(type))) throw invalid();
            } catch (InvalidMediaTypeException ex) {
                throw invalid();
            }
            String content = parse(response.body(), request);
            clock.remaining();
            return GeneratedContent.timed(content, clock.deadlineNanos());
        } catch (TimeoutException | HttpTimeoutException ex) {
            throw timeout();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            if (clock.expired()) throw timeout();
            throw unavailable();
        } catch (DeadlineHttpExchange.BodyLimitException ex) {
            if (clock.expired()) throw timeout();
            throw invalid();
        } catch (IOException ex) {
            if (clock.expired()) throw timeout();
            throw unavailable();
        } catch (EmptyAiResponseException | ExternalProviderException ex) {
            if (clock.expired()) throw timeout();
            throw ex;
        }
    }
    private String parse(byte[] payload, Generation request) {
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
            JsonNode root = reader.readTree(json);
            if (root == null || !root.isObject() || !request.requestId().toString().equals(text(root, "request_id"))
                    || !"stop".equals(text(root, "finish_reason"))) throw invalid();
            String model = text(root, "model");
            String content = text(root, "content");
            if (model.codePointCount(0, model.length()) > 128 || content.codePointCount(0, content.length()) > MAX_CONTENT) throw invalid();
            if (root.has("usage")) {
                JsonNode usage = root.path("usage");
                int prompt = tokens(usage.path("prompt_tokens"));
                int completion = tokens(usage.path("completion_tokens"));
                if ((long) prompt + completion != tokens(usage.path("total_tokens"))
                        || completion > request.maxTokens()) throw invalid();
                metrics.recordTokens(modelVersion, prompt, completion);
            }
            return content;
        } catch (JacksonException | CharacterCodingException ex) {
            throw invalid();
        }
    }

    private static String text(JsonNode root, String name) {
        JsonNode node = root.path(name);
        if (!node.isString() || node.asString().isBlank()) throw invalid();
        return node.asString();
    }

    private static int tokens(JsonNode node) {
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.asInt() < 0) throw invalid();
        return node.asInt();
    }

    private static EmptyAiResponseException invalid() {
        return new EmptyAiResponseException("Сервис AI вернул неполный или некорректный результат.");
    }

    private static ProviderTimeoutException timeout() {
        return new ProviderTimeoutException(PROVIDER, "Таймаут ожидания ответа сервиса AI.");
    }

    private static ExternalProviderException unavailable() {
        return new ExternalProviderException(PROVIDER, "Сервис AI временно недоступен.");
    }

    record HttpMessage(String role, String content) {}

    record HttpRequestBody(@JsonProperty("request_id") UUID requestId, List<HttpMessage> messages,
                       double temperature, @JsonProperty("max_tokens") int maxTokens,
                       @JsonProperty("response_format") String responseFormat) {}
}
