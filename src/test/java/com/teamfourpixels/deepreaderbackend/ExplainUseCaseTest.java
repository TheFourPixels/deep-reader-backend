package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.application.*;
import com.teamfourpixels.deepreaderbackend.domain.exception.EmptyAiResponseException;
import com.teamfourpixels.deepreaderbackend.domain.exception.TextTooLongException;
import com.teamfourpixels.deepreaderbackend.domain.model.CacheType;
import com.teamfourpixels.deepreaderbackend.domain.model.SurroundingContext;
import com.teamfourpixels.deepreaderbackend.domain.model.ExplainRequestDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.PhenomenonType;
import com.teamfourpixels.deepreaderbackend.domain.service.CacheKeyGenerator;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.AiProperties;
import com.teamfourpixels.deepreaderbackend.infrastructure.metrics.DeepReaderMetrics;
import com.teamfourpixels.deepreaderbackend.port.out.CachePort;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ExplainUseCaseTest {
    static final String VALID = """
            {"contextual_meaning":"Meaning","phenomenon_type":"idiom","explanation":"Explanation",
             "stylistic_coloring":"informal","spoiler_alert":false,"selected_text":"spoof","cached":true}
            """;
    private final CachePort cache = mock(CachePort.class);
    private final LlmPort llm = mock(LlmPort.class);
    private final JsonMapper mapper = new JsonMapper();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @Test
    void validatesCachesAndReconstructsMetadata() {
        when(llm.generate(any())).thenReturn(LlmPort.GeneratedContent.untimed(VALID));
        var service = service(TestAiSettings.mock(4096, "v2"));
        var first = service.explain(request("ru"));
        assertThat(first.selectedText()).isEqualTo("private selection");
        assertMeaning(first);
        assertThat(first.cached()).isFalse();
        assertThat(first.processingTimeMs()).isNotNegative();
        var key = ArgumentCaptor.forClass(String.class);
        var payload = ArgumentCaptor.forClass(String.class);
        verify(cache).put(key.capture(), payload.capture(), eq(CacheType.EXPLAIN), eq(Duration.ofDays(30)));
        assertThat(payload.getValue()).doesNotContain("private selection", "spoof", "cached", "processingTimeMs");
        when(cache.lookup(key.getValue(), "explain")).thenReturn(Optional.of(new CachePort.CachedValue(payload.getValue(), Instant.MAX)));
        var second = service.explain(request("ru"));
        assertThat(second.cached()).isTrue();
        assertMeaning(second);
        assertThat(second.processingTimeMs()).isNotNegative();
        assertThat(second.selectedText()).isEqualTo(first.selectedText());
        verify(llm, times(1)).generate(any());
        verify(cache, times(1)).put(any(), any(), any(), any());
        assertThat(meters.get("ai.requests.total").tag("endpoint", "explain").counter().count()).isEqualTo(2);
    }

    @Test
    void separatesProvidersAndTargetLanguages() {
        when(llm.generate(any())).thenReturn(LlmPort.GeneratedContent.untimed(VALID));
        var mock = service(TestAiSettings.mock(4096, "v2"));
        mock.explain(request("ru"));
        mock.explain(request("en"));
        service(TestAiSettings.python("http://127.0.0.1", Duration.ofSeconds(1))).explain(request("ru"));
        var keys = ArgumentCaptor.forClass(String.class);
        verify(cache, times(3)).put(keys.capture(), anyString(), eq(CacheType.EXPLAIN), any());
        assertThat(keys.getAllValues()).doesNotHaveDuplicates();
    }

    @Test
    void namespacesCacheByPromptVersionAndMessageContent() {
        when(llm.generate(any())).thenReturn(LlmPort.GeneratedContent.untimed(VALID));
        var settings = new ExplainSettings("mock", "mock-v1", "v2", 4096, 8192, 500, 0.2);
        var prompts = spy(new ExplainPromptFactory(mapper, settings));
        var service = service(settings, prompts);
        service.explain(request("ru"));
        doReturn("other-version").when(prompts).version();
        service.explain(request("ru"));
        service.explain(new ExplainRequestDomain("book", "private selection", "sentence",
                new SurroundingContext(null, null, "different paragraph", null), "ru"));
        var keys = ArgumentCaptor.forClass(String.class);
        verify(cache, times(3)).put(keys.capture(), anyString(), eq(CacheType.EXPLAIN), any());
        assertThat(keys.getAllValues()).doesNotHaveDuplicates();
    }

    @Test
    void namespacesEveryGenerationComponentAndRequestCore() {
        when(llm.generate(any())).thenReturn(LlmPort.GeneratedContent.untimed(VALID));
        var base = new ExplainSettings("python", "model-a", "v2", 4096, 8192, 500, 0.2);
        var settings = java.util.List.of(base,
                new ExplainSettings("mock", "model-a", "v2", 4096, 8192, 500, 0.2),
                new ExplainSettings("python", "model-b", "v2", 4096, 8192, 500, 0.2),
                new ExplainSettings("python", "model-a", "v2", 4096, 8192, 501, 0.2),
                new ExplainSettings("python", "model-a", "v2", 4096, 8192, 500, 0.3));
        settings.forEach(setting -> service(setting).explain(request("ru")));
        var empty = new SurroundingContext(null, null, null, null);
        for (var request : java.util.List.of(
                new ExplainRequestDomain("other-book", "private selection", "sentence", empty, "ru"),
                new ExplainRequestDomain("book", "other selection", "sentence", empty, "ru"),
                new ExplainRequestDomain("book", "private selection", "other sentence", empty, "ru"),
                request("en"),
                new ExplainRequestDomain("book", "private selection", "sentence",
                        new SurroundingContext(null, null, "paragraph", null), "ru"))) {
            service(base).explain(request);
        }
        var keys = ArgumentCaptor.forClass(String.class);
        verify(cache, times(10)).put(keys.capture(), anyString(), eq(CacheType.EXPLAIN), any());
        assertThat(keys.getAllValues()).doesNotHaveDuplicates();
    }

    @Test
    void ignoresOnlyDiscardedContextInKey() {
        when(llm.generate(any())).thenReturn(LlmPort.GeneratedContent.untimed(VALID));
        var reference = request("ru");
        var prompts = new ExplainPromptFactory(mapper, new ExplainSettings("mock", "mock-v1", "v2", 4096, 8192, 500, 0.2));
        int coreBytes = 64 + prompts.build(reference, reference.surroundingContext()).stream()
                .mapToInt(m -> m.content().getBytes(java.nio.charset.StandardCharsets.UTF_8).length).sum();
        var settings = new ExplainSettings("mock", "mock-v1", "v2", coreBytes, 8192, 500, 0.2);
        for (var chapter : java.util.List.of("first discarded chapter", "second discarded chapter")) {
            service(settings).explain(new ExplainRequestDomain("book", "private selection", "sentence",
                    new SurroundingContext(null, null, null, chapter), "ru"));
        }
        var keys = ArgumentCaptor.forClass(String.class);
        verify(cache, times(2)).put(keys.capture(), anyString(), eq(CacheType.EXPLAIN), any());
        assertThat(keys.getAllValues().get(0)).isEqualTo(keys.getAllValues().get(1));
    }

    @ParameterizedTest
    @MethodSource("invalidContent")
    void invalidOutputIsNeverCached(String content) {
        when(llm.generate(any())).thenReturn(LlmPort.GeneratedContent.untimed(content));
        assertThatThrownBy(() -> service(TestAiSettings.mock(4096, "v2")).explain(request("ru")))
                .isInstanceOf(EmptyAiResponseException.class);
        assertThat(meters.get("ai.errors.total").tag("provider", "mock").tag("error_code", "EMPTY_AI_RESPONSE").counter().count()).isEqualTo(1);
        verify(cache, never()).put(any(), any(), any(), any());
        assertThat(meters.get("ai.requests.total").tag("endpoint", "explain").counter().count()).isEqualTo(1);
    }

    static Stream<String> invalidContent() {
        return Stream.concat(fieldFailures(), Stream.of(null, "", " ", "not-json", "[]", "null", "{", "{}",
                VALID + "{}", VALID.replace("\"Meaning\"", "\" \""), VALID.replace("\"Meaning\"", "4"),
                VALID.replace("\"Explanation\"", "null"), VALID.replace("\"Explanation\"", "\"   \""), VALID.replace("\"Explanation\"", "\"\""),
                VALID.replace("\"idiom\"", "\"new_kind\""), VALID.replace("\"informal\"", "\"unknown\""),
                VALID.replace("\"spoiler_alert\":false,", ""), VALID.replace("false", "\"false\""),
                VALID.replace("false", "true"), VALID.replace("\"idiom\"", "\"IDIOM\"")));
    }

    private static Stream<String> fieldFailures() {
        var mapper = new JsonMapper();
        return Stream.of("contextual_meaning", "phenomenon_type", "explanation", "stylistic_coloring", "spoiler_alert")
                .flatMap(field -> {
                    var missing = (tools.jackson.databind.node.ObjectNode) mapper.readTree(VALID);
                    missing.remove(field);
                    var wrong = (tools.jackson.databind.node.ObjectNode) mapper.readTree(VALID);
                    wrong.put(field, 42);
                    return Stream.of(mapper.writeValueAsString(missing), mapper.writeValueAsString(wrong),
                            VALID.stripTrailing().replaceFirst("\\{", "{\"" + field + "\":null,"));
                });
    }

    private static void assertMeaning(com.teamfourpixels.deepreaderbackend.domain.model.ExplainResponseDomain result) {
        assertThat(result.contextualMeaning()).isEqualTo("Meaning");
        assertThat(result.explanation()).isEqualTo("Explanation");
        assertThat(result.phenomenonType()).isEqualTo(PhenomenonType.IDIOM);
        assertThat(result.stylisticColoring()).isEqualTo(com.teamfourpixels.deepreaderbackend.domain.model.StylisticColoring.INFORMAL);
        assertThat(result.spoilerAlert()).isFalse();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"{", "null", "[]", "{}",
            "{\"contextualMeaning\":\" \",\"phenomenonType\":\"IDIOM\",\"explanation\":\"Explanation\",\"stylisticColoring\":\"INFORMAL\"}"})
    void repairsCorruptedCacheAndThenHits(String broken) {
        when(cache.lookup(anyString(), eq("explain"))).thenReturn(Optional.of(new CachePort.CachedValue(broken, Instant.MAX)));
        when(llm.generate(any())).thenReturn(LlmPort.GeneratedContent.untimed(VALID));
        var service = service(TestAiSettings.mock(4096, "v2"));
        var first = service.explain(request("ru"));
        assertMeaning(first);
        assertThat(first.cached()).isFalse();
        var key = ArgumentCaptor.forClass(String.class);
        var value = ArgumentCaptor.forClass(String.class);
        verify(cache).put(key.capture(), value.capture(), eq(CacheType.EXPLAIN), any());
        verify(cache).evictIfValueMatches(key.getValue(), broken);
        when(cache.lookup(key.getValue(), "explain")).thenReturn(Optional.of(new CachePort.CachedValue(value.getValue(), Instant.MAX)));
        var second = service.explain(request("ru"));
        assertMeaning(second);
        assertThat(second.cached()).isTrue();
        verify(llm).generate(any());
        verify(cache, times(1)).put(any(), any(), any(), any());
    }

    @Test
    void failedRepairNeverReturnsOrStoresCorruptedValue() {
        when(cache.lookup(anyString(), eq("explain"))).thenReturn(Optional.of(new CachePort.CachedValue("broken-private-cache", Instant.MAX)));
        when(llm.generate(any())).thenReturn(LlmPort.GeneratedContent.untimed("invalid-private-provider"));
        assertThatThrownBy(() -> service(TestAiSettings.mock(4096, "v2")).explain(request("ru")))
                .isInstanceOf(EmptyAiResponseException.class).hasMessageNotContaining("private");
        verify(cache).evictIfValueMatches(anyString(), eq("broken-private-cache"));
        verify(cache, never()).put(any(), any(), any(), any());
        assertThat(meters.get("ai.requests.total").tag("endpoint", "explain").counter().count()).isEqualTo(1);
    }

    @Test
    void expiredValidCacheEntryGeneratesFreshResult() {
        String oldPayload = """
                {"contextualMeaning":"Expired meaning","phenomenonType":"METAPHOR",
                 "explanation":"Expired explanation","stylisticColoring":"LITERARY"}
                """;
        when(cache.lookup(anyString(), eq("explain")))
                .thenReturn(Optional.of(new CachePort.CachedValue(oldPayload, Instant.EPOCH)));
        when(llm.generate(any())).thenReturn(LlmPort.GeneratedContent.untimed(VALID));

        var result = service(TestAiSettings.mock(4096, "v2")).explain(request("ru"));

        assertThat(result.cached()).isFalse();
        assertMeaning(result);
        assertThat(result.selectedText()).isEqualTo("private selection");
        verify(llm).generate(any());
        var key = ArgumentCaptor.forClass(String.class);
        var value = ArgumentCaptor.forClass(String.class);
        verify(cache).put(key.capture(), value.capture(), eq(CacheType.EXPLAIN), eq(Duration.ofDays(30)));
        assertThat(value.getValue()).doesNotContain("Expired");
        verify(cache).lookup(key.getValue(), "explain");
    }

    @Test
    void expiredGenerationCannotBeCached() {
        when(llm.generate(any())).thenReturn(LlmPort.GeneratedContent.timed(VALID, System.nanoTime() - 1));
        assertThatThrownBy(() -> service(TestAiSettings.mock(4096, "v2")).explain(request("ru")))
                .isInstanceOf(com.teamfourpixels.deepreaderbackend.domain.exception.ProviderTimeoutException.class);
        verify(cache, never()).put(any(), any(), any(), any());
    }

    @Test
    void acceptedGenerationRemainsSuccessfulWhenDeadlinePassesDuringCacheWrite() {
        AtomicLong deadline = new AtomicLong();
        when(llm.generate(any())).thenAnswer(call -> {
            long end = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            deadline.set(end);
            return LlmPort.GeneratedContent.timed(VALID, end);
        });
        doAnswer(call -> {
            LockSupport.parkNanos(Math.max(0, deadline.get() - System.nanoTime() + Duration.ofMillis(5).toNanos()));
            return null;
        }).when(cache).put(any(), any(), any(), any());

        var result = service(TestAiSettings.mock(4096, "v2")).explain(request("ru"));

        assertThat(System.nanoTime() - deadline.get()).isPositive();
        assertThat(result.cached()).isFalse();
        verify(cache).put(any(), any(), eq(CacheType.EXPLAIN), any());
    }

    @Test
    void rejectsExcessiveCoreBeforeCacheAndGeneration() {
        var service = service(TestAiSettings.mock(1600, "v2"));
        var request = new ExplainRequestDomain("book", "🧪".repeat(500), "sentence", new SurroundingContext(null, null, null, null), "ru");
        assertThatThrownBy(() -> service.explain(request)).isInstanceOf(TextTooLongException.class);
        verifyNoInteractions(llm, cache);
    }

    private ExplainUseCaseImpl service(AiProperties properties) {
        var settings = new ExplainSettings(properties.llm().provider(), properties.modelVersion(), properties.promptVersion(),
                properties.maxContextTokens(), properties.modelContextWindow(), properties.maxOutputTokens(), properties.temperature());
        return service(settings);
    }

    private ExplainUseCaseImpl service(ExplainSettings settings) {
        return service(settings, new ExplainPromptFactory(mapper, settings));
    }

    private ExplainUseCaseImpl service(ExplainSettings settings, ExplainPromptFactory prompts) {
        return new ExplainUseCaseImpl(new ExplainMessageBudget(prompts, settings), prompts,
                new ExplainResultParser(mapper), new CacheKeyGenerator(), cache, llm, mapper,
                new DeepReaderMetrics(meters), settings, 30);
    }

    private ExplainRequestDomain request(String language) {
        return new ExplainRequestDomain("book", "private selection", "sentence", new SurroundingContext(null, null, null, null), language);
    }
}
