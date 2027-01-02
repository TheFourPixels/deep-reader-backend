package com.teamfourpixels.deepreaderbackend.application;

import com.teamfourpixels.deepreaderbackend.domain.exception.EmptyAiResponseException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderTimeoutException;
import com.teamfourpixels.deepreaderbackend.domain.exception.TextTooLongException;
import com.teamfourpixels.deepreaderbackend.domain.model.CacheType;
import com.teamfourpixels.deepreaderbackend.domain.model.ExplainRequestDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.ExplainResponseDomain;
import com.teamfourpixels.deepreaderbackend.domain.service.CacheKeyGenerator;
import com.teamfourpixels.deepreaderbackend.port.in.ExplainUseCase;
import com.teamfourpixels.deepreaderbackend.port.out.AiMetrics;
import com.teamfourpixels.deepreaderbackend.port.out.CachePort;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort.GeneratedContent;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort.Generation;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class ExplainUseCaseImpl implements ExplainUseCase {
    private static final Logger log = LoggerFactory.getLogger(ExplainUseCaseImpl.class);

    private final ExplainMessageBudget budget;
    private final ExplainPromptFactory prompts;
    private final ExplainResultParser parser;
    private final CacheKeyGenerator keys;
    private final CachePort cache;
    private final LlmPort llm;
    private final ObjectMapper mapper;
    private final AiMetrics metrics;
    private final ExplainSettings settings;
    private final Duration ttl;

    public ExplainUseCaseImpl(ExplainMessageBudget budget, ExplainPromptFactory prompts, ExplainResultParser parser,
                              CacheKeyGenerator keys, CachePort cache, LlmPort llm, ObjectMapper mapper,
                              AiMetrics metrics, ExplainSettings settings,
                              @Value("${app.cache.explain-ttl-days:30}") int ttlDays) {
        this.budget = budget;
        this.prompts = prompts;
        this.parser = parser;
        this.keys = keys;
        this.cache = cache;
        this.llm = llm;
        this.mapper = mapper;
        this.metrics = metrics;
        this.settings = settings;
        this.ttl = Duration.ofDays(ttlDays);
    }

    @Override
    public ExplainResponseDomain explain(ExplainRequestDomain request) {
        long start = System.nanoTime();
        metrics.incrementRequest("explain");
        List<Message> messages;
        try {
            messages = budget.prepare(request);
        } catch (TextTooLongException ex) {
            metrics.recordError("TEXT_TOO_LONG", settings.provider());
            throw ex;
        }
        String key = keys.hash(mapper.writeValueAsString(List.of("explain-v2", settings.provider(),
                settings.modelVersion(), prompts.version(), settings.temperature(), settings.maxOutputTokens(),
                request.bookId(), messages.getFirst().content(), messages.getLast().content())));
        var cached = cache.lookup(key, "explain");
        if (cached.isPresent()) {
            var entry = cached.get();
            try {
                var result = parser.parseCached(entry.value());
                if (entry.expiresAt().isAfter(Instant.now())) return response(request, result, true, start);
            } catch (EmptyAiResponseException ex) {
                log.warn("Invalid explain cache entry");
                cache.evictIfValueMatches(key, entry.value());
            }
        }

        GeneratedContent generated = llm.generate(new Generation(UUID.randomUUID(), messages,
                settings.temperature(), settings.maxOutputTokens()));
        checkDeadline(generated);
        ExplainResultParser.Result result;
        try {
            result = parser.parse(generated.content());
        } catch (EmptyAiResponseException ex) {
            checkDeadline(generated);
            metrics.recordError("EMPTY_AI_RESPONSE", settings.provider());
            throw ex;
        }
        String payload = mapper.writeValueAsString(result);
        checkDeadline(generated);
        cache.put(key, payload, CacheType.EXPLAIN, ttl);
        return response(request, result, false, start);
    }

    private void checkDeadline(GeneratedContent result) {
        if (result.deadlineNanos().isPresent() && System.nanoTime() - result.deadlineNanos().getAsLong() >= 0) {
            metrics.recordError("EXTERNAL_PROVIDER_TIMEOUT", settings.provider());
            throw new ProviderTimeoutException(settings.provider(), "Таймаут ожидания ответа сервиса AI.");
        }
    }

    private static ExplainResponseDomain response(ExplainRequestDomain request, ExplainResultParser.Result result,
                                                  boolean cached, long start) {
        return new ExplainResponseDomain(request.selectedText(), result.contextualMeaning(), result.phenomenonType(),
                result.explanation(), result.stylisticColoring(), false, cached,
                Duration.ofNanos(System.nanoTime() - start).toMillis());
    }
}
