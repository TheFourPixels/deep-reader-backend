package com.teamfourpixels.deepreaderbackend.application;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.teamfourpixels.deepreaderbackend.domain.exception.ExternalProviderException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderTimeoutException;
import com.teamfourpixels.deepreaderbackend.domain.model.CacheType;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationRequestDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationResponseDomain;
import com.teamfourpixels.deepreaderbackend.domain.service.CacheKeyGenerator;
import com.teamfourpixels.deepreaderbackend.port.in.TranslateUseCase;
import com.teamfourpixels.deepreaderbackend.port.out.AiMetrics;
import com.teamfourpixels.deepreaderbackend.port.out.CachePort;
import com.teamfourpixels.deepreaderbackend.port.out.CachePort.CachedValue;
import com.teamfourpixels.deepreaderbackend.port.out.TranslationPort;
import com.teamfourpixels.deepreaderbackend.port.out.TranslationPort.TranslatedContent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

@Service
public class TranslateUseCaseImpl implements TranslateUseCase {

    private static final Logger log = LoggerFactory.getLogger(TranslateUseCaseImpl.class);

    private final CacheKeyGenerator keyGenerator;
    private final CachePort cache;
    private final TranslationPort translator;
    private final AiMetrics metrics;
    private final ObjectMapper objectMapper;
    private final ObjectReader cacheReader;
    private final String provider;
    private final Duration translateCacheTtl;

    public TranslateUseCaseImpl(CacheKeyGenerator keyGenerator,
                                CachePort cache,
                                TranslationPort translator,
                                AiMetrics metrics,
                                ObjectMapper objectMapper,
                                @Value("${app.ai.translator.provider:mock}") String provider,
                                @Value("${app.cache.translate-ttl-days:90}") int translateTtlDays) {
        this.keyGenerator = keyGenerator;
        this.cache = cache;
        this.translator = translator;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.cacheReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        this.provider = provider;
        this.translateCacheTtl = Duration.ofDays(translateTtlDays);
    }

    @Override
    public TranslationResponseDomain translate(TranslationRequestDomain request) {
        metrics.incrementRequest("translate");

        String cacheKey = keyGenerator.hash(objectMapper.writeValueAsString(Arrays.asList("translate-v3", "translate",
                provider, request.text(),
                request.sourceLanguage() == null ? null : request.sourceLanguage().toLowerCase(Locale.ROOT),
                request.targetLanguage().toLowerCase(Locale.ROOT))));

        Optional<CachedValue> cached = cache.lookup(cacheKey, "translate");
        if (cached.isPresent()) {
            CachedValue hit = cached.get();
            TranslationCacheEntry entry = readCacheEntry(hit.value());
            if (entry == null) {
                log.warn("Invalid translate cache entry");
                cache.evictIfValueMatches(cacheKey, hit.value());
            } else if (hit.expiresAt().isAfter(Instant.now())) {
                String sourceLanguage = entry.sourceLanguage();
                if (sourceLanguage == null && nonBlank(request.sourceLanguage())) sourceLanguage = request.sourceLanguage();
                return new TranslationResponseDomain(entry.translatedText(), sourceLanguage, request.targetLanguage(), true);
            }
        }
        TranslatedContent translated = translator.translate(request);
        checkDeadline(translated);
        TranslationResponseDomain response = translated.response();
        if (response == null || !nonBlank(response.translatedText())
                || (response.sourceLanguage() != null && !nonBlank(response.sourceLanguage()))) {
            checkDeadline(translated);
            metrics.recordError("TRANSLATION_FAILED", provider);
            throw new ExternalProviderException(provider, "Сервис перевода вернул некорректный результат.");
        }
        String sourceLanguage = response.sourceLanguage();
        if (sourceLanguage == null && nonBlank(request.sourceLanguage())) sourceLanguage = request.sourceLanguage();
        TranslationResponseDomain result = new TranslationResponseDomain(
                response.translatedText(), sourceLanguage, request.targetLanguage(), false);
        String payload;
        try {
            payload = objectMapper.writeValueAsString(new TranslationCacheEntry(
                    result.translatedText(), result.sourceLanguage()));
        } catch (JacksonException ex) {
            checkDeadline(translated);
            log.warn("Could not serialize translate cache entry");
            return result;
        }
        checkDeadline(translated);
        cache.put(cacheKey, payload, CacheType.TRANSLATE, translateCacheTtl);
        return result;
    }

    private TranslationCacheEntry readCacheEntry(String value) {
        try {
            JsonNode root = cacheReader.readTree(value);
            if (root == null || !root.isObject()) return null;
            JsonNode text = root.path("translated_text");
            JsonNode source = root.path("source_language");
            if (!text.isString() || !nonBlank(text.asString())) return null;
            if (source.isMissingNode() || source.isNull()) return new TranslationCacheEntry(text.asString(), null);
            if (!source.isString() || !nonBlank(source.asString())) return null;
            return new TranslationCacheEntry(text.asString(), source.asString());
        } catch (JacksonException ex) {
            return null;
        }
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private void checkDeadline(TranslatedContent result) {
        if (result.deadlineNanos().isPresent() && System.nanoTime() - result.deadlineNanos().getAsLong() >= 0) {
            metrics.recordError("EXTERNAL_PROVIDER_TIMEOUT", provider);
            throw new ProviderTimeoutException(provider, "Таймаут ожидания ответа сервиса перевода.");
        }
    }

    record TranslationCacheEntry(
            @JsonProperty("translated_text") String translatedText,
            @JsonProperty("source_language") String sourceLanguage
    ) {}
}
