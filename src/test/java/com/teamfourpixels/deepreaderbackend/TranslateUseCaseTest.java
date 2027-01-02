package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.application.TranslateUseCaseImpl;
import com.teamfourpixels.deepreaderbackend.domain.exception.ExternalProviderException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderTimeoutException;
import com.teamfourpixels.deepreaderbackend.domain.model.CacheType;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationRequestDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationResponseDomain;
import com.teamfourpixels.deepreaderbackend.domain.service.CacheKeyGenerator;
import com.teamfourpixels.deepreaderbackend.infrastructure.metrics.DeepReaderMetrics;
import com.teamfourpixels.deepreaderbackend.port.out.CachePort;
import com.teamfourpixels.deepreaderbackend.port.out.TranslationPort;
import com.teamfourpixels.deepreaderbackend.port.out.TranslationPort.TranslatedContent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TranslateUseCaseTest {

    @Mock
    private CachePort cachePort;

    @Mock
    private TranslationPort translationPort;

    private CacheKeyGenerator keyGenerator;
    private DeepReaderMetrics metrics;
    private ObjectMapper objectMapper;
    private TranslateUseCaseImpl translateUseCase;

    @BeforeEach
    void setUp() {
        keyGenerator = new CacheKeyGenerator();
        metrics = new DeepReaderMetrics(new SimpleMeterRegistry());
        objectMapper = JsonMapper.builder().build();
        translateUseCase = service("deepl", translationPort);
    }

    @Test
    void testTranslateCacheHitWithJsonPreservesDetectedSourceLanguage() {
        TranslationRequestDomain req = new TranslationRequestDomain("Hello world", null, "ru");
        String cachedJson = "{\"translated_text\":\"Привет мир\",\"source_language\":\"en\"}";

        when(cachePort.lookup(anyString(), eq("translate"))).thenReturn(hit(cachedJson));

        TranslationResponseDomain result = translateUseCase.translate(req);

        assertTrue(result.cached());
        assertEquals("Привет мир", result.translatedText());
        assertEquals("en", result.sourceLanguage());
        assertEquals("ru", result.targetLanguage());
        verify(translationPort, never()).translate(any());
    }

    @Test
    void testTranslateCacheHitFallsBackToRequestLanguageWhenCacheOmitsIt() {
        TranslationRequestDomain req = new TranslationRequestDomain("Hello world", "en", "ru");

        when(cachePort.lookup(anyString(), eq("translate")))
                .thenReturn(hit("{\"translated_text\":\"Привет мир\"}"));

        TranslationResponseDomain result = translateUseCase.translate(req);

        assertTrue(result.cached());
        assertEquals("Привет мир", result.translatedText());
        assertEquals("en", result.sourceLanguage());
        assertEquals("ru", result.targetLanguage());
        verify(translationPort, never()).translate(any());
    }

    @Test
    void testTranslateCacheMissCallsTranslationPortAndCachesJson() {
        TranslationRequestDomain req = new TranslationRequestDomain("Hello world", null, "ru");
        TranslationResponseDomain response = new TranslationResponseDomain("Привет мир", "en", "ru", false);

        when(translationPort.translate(any())).thenReturn(TranslatedContent.untimed(response));

        TranslationResponseDomain result = translateUseCase.translate(req);

        assertFalse(result.cached());
        assertEquals("Привет мир", result.translatedText());
        assertEquals("en", result.sourceLanguage());
        verify(translationPort, times(1)).translate(any());
        verify(cachePort).put(anyString(), contains("Привет мир"), eq(CacheType.TRANSLATE), eq(Duration.ofDays(90)));
    }

    @Test
    void reconstructsRequestMetadataOnMissAndHit() {
        storage();
        TranslationRequestDomain request = new TranslationRequestDomain("Hello", "en", "ru");
        when(translationPort.translate(request)).thenReturn(TranslatedContent.untimed(
                new TranslationResponseDomain("Привет", null, "wrong", true)));

        assertEquals(new TranslationResponseDomain("Привет", "en", "ru", false), translateUseCase.translate(request));
        assertEquals(new TranslationResponseDomain("Привет", "en", "ru", true), translateUseCase.translate(request));
        verify(translationPort).translate(request);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{", "null", "plain text", "\"plain text\"", "[]", "",
            "{\"translated_text\":null}", "{\"translated_text\":\"\"}", "{\"translated_text\":\" \"}",
            "{\"translated_text\":1}", "{\"translated_text\":\"ok\",\"source_language\":1}",
            "{\"translated_text\":\"ok\",\"source_language\":\" \"}",
            "{\"translated_text\":\"a\",\"translated_text\":\"b\"}", "{\"translated_text\":\"ok\"}{}"})
    void repairsInvalidCacheAndTheNextRequestHits(String invalid) {
        Map<String, String> storage = storage();
        String key = keyGenerator.hash("[\"translate-v3\",\"translate\",\"deepl\",\"Hello\",null,\"ru\"]");
        storage.put(key, invalid);
        TranslationRequestDomain req = new TranslationRequestDomain("Hello", null, "ru");
        when(translationPort.translate(req)).thenReturn(translation("Привет", "EN"));

        assertEquals(new TranslationResponseDomain("Привет", "EN", "ru", false), translateUseCase.translate(req));
        assertEquals(new TranslationResponseDomain("Привет", "EN", "ru", true), translateUseCase.translate(req));
        verify(cachePort).evictIfValueMatches(key, invalid);
        verify(cachePort).put(eq(key), anyString(), eq(CacheType.TRANSLATE), eq(Duration.ofDays(90)));
        verify(translationPort).translate(req);
    }

    @Test
    void doesNotReturnCorruptedValueWhenRegenerationFails() {
        when(cachePort.lookup(anyString(), eq("translate"))).thenReturn(hit("stale"));
        ExternalProviderException failure = new ExternalProviderException("deepl", "unavailable");
        when(translationPort.translate(any())).thenThrow(failure);

        assertSame(failure, assertThrows(ExternalProviderException.class, () ->
                translateUseCase.translate(new TranslationRequestDomain("Hello", "en", "ru"))));
        verify(cachePort).evictIfValueMatches(anyString(), eq("stale"));
        verify(cachePort, never()).put(any(), any(), any(), any());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\n\t"})
    void neverStoresAnInvalidProviderTranslation(String text) {
        when(translationPort.translate(any())).thenReturn(translation(text, null));
        assertThrows(ExternalProviderException.class, () ->
                translateUseCase.translate(new TranslationRequestDomain("Hello", null, "ru")));
        verify(cachePort, never()).put(any(), any(), any(), any());
    }

    @Test
    void doesNotRetryL2WriteAsRawText() {
        when(translationPort.translate(any())).thenReturn(translation("Привет", null));
        var failure = new org.springframework.dao.DataAccessResourceFailureException("cache unavailable");
        doThrow(failure).when(cachePort).put(any(), any(), any(), any());

        assertSame(failure, assertThrows(org.springframework.dao.DataAccessResourceFailureException.class, () ->
                translateUseCase.translate(new TranslationRequestDomain("Hello", null, "ru"))));
        verify(cachePort).put(anyString(), contains("translated_text"), eq(CacheType.TRANSLATE), eq(Duration.ofDays(90)));
    }

    @Test
    void isolatesProviderLanguageAndExactText() {
        storage();
        TranslationPort mockTranslator = mock(TranslationPort.class);
        when(translationPort.translate(any())).thenReturn(translation("real", null));
        when(mockTranslator.translate(any())).thenReturn(translation("mock", null));
        TranslateUseCaseImpl mockService = service("mock", mockTranslator);

        var request = new TranslationRequestDomain("Hello:world", null, "ru");
        assertEquals("mock", mockService.translate(request).translatedText());
        assertEquals("real", translateUseCase.translate(request).translatedText());
        assertFalse(translateUseCase.translate(new TranslationRequestDomain("Ｈello:world", null, "RU")).cached());
        assertTrue(mockService.translate(request).cached());
        assertFalse(translateUseCase.translate(new TranslationRequestDomain("Hello:world", "auto", "ru")).cached());
        assertFalse(translateUseCase.translate(new TranslationRequestDomain("Hello:world", "en", "ru")).cached());
        assertFalse(translateUseCase.translate(new TranslationRequestDomain("Hello:world", null, "en")).cached());
        assertFalse(translateUseCase.translate(new TranslationRequestDomain("Another text", null, "ru")).cached());
        assertFalse(translateUseCase.translate(new TranslationRequestDomain("Hello", "world:auto", "ru")).cached());

        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(cachePort, times(8)).put(keys.capture(), anyString(), eq(CacheType.TRANSLATE), eq(Duration.ofDays(90)));
        assertEquals(8, keys.getAllValues().stream().distinct().count());
        verify(mockTranslator).translate(request);
    }

    @Test
    void differentProviderTextsNeverShareTranslationCacheEntry() {
        Map<String, String> saved = storage();
        String[] texts = {"Hello world", "Hello  world", "Hello\nworld", "Hello\tworld",
                "Ｈello world", "Hello\u200B world", "Hello\u00AD world", " Hello world "};
        when(translationPort.translate(any())).thenAnswer(call -> {
            TranslationRequestDomain input = call.getArgument(0);
            return translation("translated:" + input.text(), null);
        });

        for (String text : texts) {
            TranslationRequestDomain request = new TranslationRequestDomain(text, null, "ru");
            TranslationResponseDomain miss = translateUseCase.translate(request);
            TranslationResponseDomain hit = translateUseCase.translate(request);
            assertEquals("translated:" + text, miss.translatedText());
            assertFalse(miss.cached());
            assertEquals(miss.translatedText(), hit.translatedText());
            assertTrue(hit.cached());
        }

        assertEquals(texts.length, saved.size());
        verify(translationPort, times(texts.length)).translate(any());
    }

    @Test
    void ignoresOldNormalizedTranslationKey() {
        Map<String, String> saved = storage();
        String oldKey = keyGenerator.hash("[\"translate-v2\",\"translate\",\"deepl\",\"Hello world\",null,\"ru\"]");
        saved.put(oldKey, "{\"translated_text\":\"stale\"}");
        TranslationRequestDomain request = new TranslationRequestDomain("Hello world", null, "ru");
        when(translationPort.translate(request)).thenReturn(translation("fresh", null));

        assertEquals("fresh", translateUseCase.translate(request).translatedText());
        assertEquals(2, saved.size());
        verify(cachePort, never()).evictIfValueMatches(eq(oldKey), anyString());
    }

    private TranslateUseCaseImpl service(String provider, TranslationPort translator) {
        return new TranslateUseCaseImpl(keyGenerator, cachePort, translator, metrics, objectMapper, provider, 90);
    }

    @Test
    void doesNotCacheSuccessfulProviderContentWhenDeadlineHasExpired() {
        when(translationPort.translate(any())).thenReturn(TranslatedContent.timed(
                new TranslationResponseDomain("Привет", "en", "ru", false), System.nanoTime() - 1));

        assertThrows(ProviderTimeoutException.class, () ->
                translateUseCase.translate(new TranslationRequestDomain("Hello", "en", "ru")));
        verify(cachePort, never()).put(any(), any(), any(), any());
    }

    @Test
    void acceptedTranslationRemainsSuccessfulWhenDeadlinePassesDuringCacheWrite() {
        AtomicLong deadline = new AtomicLong();
        when(translationPort.translate(any())).thenAnswer(call -> {
            long end = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            deadline.set(end);
            return TranslatedContent.timed(new TranslationResponseDomain("Привет", "en", "ru", false), end);
        });
        doAnswer(call -> {
            LockSupport.parkNanos(Math.max(0, deadline.get() - System.nanoTime() + Duration.ofMillis(5).toNanos()));
            return null;
        }).when(cachePort).put(any(), any(), any(), any());

        TranslationResponseDomain result = translateUseCase.translate(new TranslationRequestDomain("Hello", "en", "ru"));

        assertTrue(System.nanoTime() - deadline.get() > 0);
        assertFalse(result.cached());
        verify(cachePort).put(any(), any(), eq(CacheType.TRANSLATE), any());
    }

    private static TranslatedContent translation(String value, String source) {
        return TranslatedContent.untimed(new TranslationResponseDomain(value, source, "ru", false));
    }

    private Map<String, String> storage() {
        Map<String, String> saved = new HashMap<>();
        when(cachePort.lookup(anyString(), eq("translate"))).thenAnswer(call ->
                Optional.ofNullable(saved.get(call.getArgument(0))).flatMap(TranslateUseCaseTest::hit));
        doAnswer(call -> {
            saved.put(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(cachePort).put(any(), any(), any(), any());
        return saved;
    }

    private static Optional<CachePort.CachedValue> hit(String value) {
        return Optional.of(new CachePort.CachedValue(value, Instant.now().plus(Duration.ofDays(1))));
    }
}
