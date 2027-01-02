package com.teamfourpixels.deepreaderbackend.adapter.out.translate;

import com.teamfourpixels.deepreaderbackend.adapter.out.http.DeadlineHttpExchange;
import jakarta.annotation.PreDestroy;
import com.teamfourpixels.deepreaderbackend.domain.exception.ExternalProviderException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderRequestRejectedException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderTimeoutException;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationRequestDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationResponseDomain;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.AiProperties;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.RestClientConfig;
import com.teamfourpixels.deepreaderbackend.infrastructure.metrics.DeepReaderMetrics;
import com.teamfourpixels.deepreaderbackend.port.out.TranslationPort;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.TimeoutException;

@Component
@ConditionalOnProperty(name = "app.ai.translator.provider", havingValue = "deepl")
public class DeepLTranslationAdapter implements TranslationPort, AutoCloseable {
    private static final String PROVIDER = "deepl";
    private static final int MAX_RESPONSE_BYTES = 800_000;
    private final HttpClient client;
    private final URI endpoint;
    private final String apiKey;
    private final Duration deadline;
    private final DeepReaderMetrics metrics;
    private final CircuitBreaker breaker;
    private final ObjectReader reader;

    @Autowired
    public DeepLTranslationAdapter(@Value("${app.ai.deepl.api-key}") String apiKey, AiProperties properties,
                                  @Qualifier("deepLCircuitBreaker") CircuitBreaker breaker,
                                  DeepReaderMetrics metrics, ObjectMapper mapper) {
        this(origin(apiKey), apiKey, properties.deepl().deadline(), breaker, metrics, mapper);
    }

    DeepLTranslationAdapter(URI origin, String apiKey, Duration deadline, CircuitBreaker breaker,
                            DeepReaderMetrics metrics, ObjectMapper mapper) {
        this.apiKey = apiKey;
        this.deadline = deadline;
        this.client = RestClientConfig.createClient(Duration.ofSeconds(2), deadline);
        this.endpoint = origin.resolve("/v2/translate");
        this.metrics = metrics;
        this.breaker = breaker;
        this.reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    @PreDestroy
    @Override
    public void close() { client.shutdownNow(); }

    private static URI origin(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) throw new IllegalArgumentException("DEEPL_API_KEY is required in deepl mode");
        return URI.create(apiKey.endsWith(":fx") ? "https://api-free.deepl.com" : "https://api.deepl.com");
    }

    @Override
    public TranslatedContent translate(TranslationRequestDomain request) {
        if (request == null || request.text() == null || request.text().isBlank()
                || request.targetLanguage() == null || request.targetLanguage().isBlank()) {
            throw new IllegalArgumentException("Translation text and target language are required");
        }
        long start = System.nanoTime();
        boolean success = false;
        try {
            var response = breaker.executeSupplier(() -> execute(request));
            success = true;
            return response;
        } catch (ProviderTimeoutException ex) {
            metrics.recordError("EXTERNAL_PROVIDER_TIMEOUT", PROVIDER);
            throw ex;
        } catch (CallNotPermittedException | ExternalProviderException ex) {
            metrics.recordError("TRANSLATION_FAILED", PROVIDER);
            throw ex;
        } finally {
            metrics.recordProviderDuration(PROVIDER, Duration.ofNanos(System.nanoTime() - start), success);
        }
    }

    private TranslatedContent execute(TranslationRequestDomain request) {
        var clock = new DeadlineHttpExchange(deadline);
        String form = "text=" + encode(request.text()) + "&target_lang=" + encode(request.targetLanguage().toUpperCase(Locale.ROOT));
        if (request.sourceLanguage() != null && !request.sourceLanguage().isBlank()) {
            form += "&source_lang=" + encode(request.sourceLanguage().toUpperCase(Locale.ROOT));
        }
        try {
            var http = HttpRequest.newBuilder(endpoint).timeout(clock.remaining())
                    .header("Authorization", "DeepL-Auth-Key " + apiKey)
                    .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8)).build();
            var response = clock.send(client, http, MAX_RESPONSE_BYTES);
            int status = response.statusCode();
            if (status == 504) throw timeout();
            if (status >= 400 && status < 500 && status != 429) throw new ProviderRequestRejectedException(PROVIDER);
            if (status != 200) throw failed();
            try {
                var type = MediaType.parseMediaType(response.headers().firstValue("Content-Type").orElse(""));
                if (!MediaType.APPLICATION_JSON.isCompatibleWith(type)) throw failed();
            } catch (InvalidMediaTypeException ex) {
                throw failed();
            }
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response.body())).toString();
            JsonNode root = reader.readTree(json);
            if (root == null || !root.isObject() || !root.path("translations").isArray() || root.path("translations").isEmpty()) throw failed();
            JsonNode first = root.path("translations").get(0);
            if (!first.isObject() || !first.path("text").isString() || first.path("text").asString().isBlank()) throw failed();
            String source = request.sourceLanguage() == null || request.sourceLanguage().isBlank() ? null : request.sourceLanguage();
            if (first.hasNonNull("detected_source_language")) {
                JsonNode language = first.path("detected_source_language");
                if (!language.isString() || language.asString().isBlank()) throw failed();
                source = language.asString();
            }
            var result = new TranslationResponseDomain(first.path("text").asString(), source, request.targetLanguage(), false);
            clock.remaining();
            return TranslatedContent.timed(result, clock.deadlineNanos());
        } catch (TimeoutException | HttpTimeoutException ex) {
            throw timeout();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            if (clock.expired()) throw timeout();
            throw failed();
        } catch (JacksonException | IOException ex) {
            if (clock.expired()) throw timeout();
            throw failed();
        } catch (ExternalProviderException ex) {
            if (clock.expired()) throw timeout();
            throw ex;
        }
    }

    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    private static ExternalProviderException failed() { return new ExternalProviderException(PROVIDER, "Сервис перевода вернул ошибку или некорректный результат."); }
    private static ProviderTimeoutException timeout() { return new ProviderTimeoutException(PROVIDER, "Таймаут ожидания ответа сервиса перевода."); }
}
