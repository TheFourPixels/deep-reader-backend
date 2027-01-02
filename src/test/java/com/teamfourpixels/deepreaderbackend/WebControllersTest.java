package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.adapter.in.web.ExplainController;
import com.teamfourpixels.deepreaderbackend.adapter.in.web.GlobalExceptionHandler;
import com.teamfourpixels.deepreaderbackend.adapter.in.web.SystemController;
import com.teamfourpixels.deepreaderbackend.adapter.in.web.TranslateController;
import com.teamfourpixels.deepreaderbackend.config.JsonConfig;
import com.teamfourpixels.deepreaderbackend.domain.exception.EmptyAiResponseException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ExternalProviderException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderTimeoutException;
import com.teamfourpixels.deepreaderbackend.domain.exception.TextTooLongException;
import com.teamfourpixels.deepreaderbackend.domain.model.ExplainResponseDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.PhenomenonType;
import com.teamfourpixels.deepreaderbackend.domain.model.StylisticColoring;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationResponseDomain;
import com.teamfourpixels.deepreaderbackend.infrastructure.metrics.DeepReaderMetrics;
import com.teamfourpixels.deepreaderbackend.port.in.ExplainUseCase;
import com.teamfourpixels.deepreaderbackend.port.in.TranslateUseCase;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        ExplainController.class,
        TranslateController.class,
        SystemController.class,
        GlobalExceptionHandler.class
})
@Import(JsonConfig.class)
class WebControllersTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ExplainUseCase explainUseCase;

    @MockitoBean
    private TranslateUseCase translateUseCase;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private DeepReaderMetrics metrics;

    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = JsonMapper.builder().build();
    }

    @Test
    void testExplainSuccess200() throws Exception {
        ExplainResponseDomain domain = new ExplainResponseDomain(
                "clocks were striking thirteen",
                "Часы пробили тринадцать",
                PhenomenonType.METAPHOR,
                "Известная антиутопическая метафора Оруэлла",
                StylisticColoring.LITERARY,
                false,
                false,
                150L
        );
        when(explainUseCase.explain(any())).thenReturn(domain);

        String json = """
                {
                  "book_id": "1984",
                  "selected_text": "clocks were striking thirteen",
                  "current_sentence": "It was a bright cold day in April, and the clocks were striking thirteen.",
                  "surrounding_context": {
                    "sentences_before": [],
                    "sentences_after": []
                  },
                  "target_language": "ru"
                }
                """;

        mockMvc.perform(post("/api/v1/explain")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.selected_text", is("clocks were striking thirteen")))
                .andExpect(jsonPath("$.contextual_meaning", is("Часы пробили тринадцать")))
                .andExpect(jsonPath("$.phenomenon_type", is("metaphor")))
                .andExpect(jsonPath("$.stylistic_coloring", is("literary")))
                .andExpect(jsonPath("$.cached", is(false)))
                .andExpect(jsonPath("$.explanation", not(emptyOrNullString())))
                .andExpect(jsonPath("$.spoiler_alert", is(false)))
                .andExpect(jsonPath("$.processing_time_ms", is(150)));
    }

    @Test
    void testExplainValidationErrorMissingSelectedText400() throws Exception {
        String json = """
                {
                  "book_id": "1984",
                  "current_sentence": "Some sentence",
                  "surrounding_context": {
                    "sentences_before": [],
                    "sentences_after": []
                  }
                }
                """;

        mockMvc.perform(post("/api/v1/explain")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code", is("INVALID_INPUT")))
                .andExpect(jsonPath("$.message", containsString("Ошибка валидации")));
    }

    @Test
    void testExplainTextTooLong400() throws Exception {
        when(explainUseCase.explain(any()))
                .thenThrow(new TextTooLongException("Выделенный текст превышает допустимый лимит"));

        String json = """
                {
                  "book_id": "1984",
                  "selected_text": "some text",
                  "current_sentence": "Some sentence",
                  "surrounding_context": {
                    "sentences_before": [],
                    "sentences_after": []
                  }
                }
                """;

        mockMvc.perform(post("/api/v1/explain")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code", is("TEXT_TOO_LONG")))
                .andExpect(jsonPath("$.message", is("Выделенный текст вместе с текущим предложением превышает допустимый лимит.")));
    }

    @Test
    void testExplainEmptyAiResponse422() throws Exception {
        when(explainUseCase.explain(any()))
                .thenThrow(new EmptyAiResponseException("Провайдер AI вернул пустой ответ"));

        String json = """
                {
                  "book_id": "1984",
                  "selected_text": "some text",
                  "current_sentence": "Some sentence",
                  "surrounding_context": {
                    "sentences_before": [],
                    "sentences_after": []
                  }
                }
                """;

        mockMvc.perform(post("/api/v1/explain")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error_code", is("EMPTY_AI_RESPONSE")))
                .andExpect(jsonPath("$.message", is("Не удалось получить корректное объяснение без спойлеров.")));
    }

    @Test
    void testExplainProviderTimeout504() throws Exception {
        when(explainUseCase.explain(any()))
                .thenThrow(new ProviderTimeoutException("python", "provider-timeout-private-detail"));

        String json = """
                {
                  "book_id": "1984",
                  "selected_text": "some text",
                  "current_sentence": "Some sentence",
                  "surrounding_context": {
                    "sentences_before": [],
                    "sentences_after": []
                  }
                }
                """;

        mockMvc.perform(post("/api/v1/explain")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.error_code", is("EXTERNAL_PROVIDER_TIMEOUT")))
                .andExpect(jsonPath("$.message", containsString("Таймаут ожидания ответа")));
    }

    @Test
    void testExplainExternalProviderError502() throws Exception {
        when(explainUseCase.explain(any()))
                .thenThrow(new ExternalProviderException("python", "provider-private-canary"));

        String json = """
                {
                  "book_id": "1984",
                  "selected_text": "some text",
                  "current_sentence": "Some sentence",
                  "surrounding_context": {
                    "sentences_before": [],
                    "sentences_after": []
                  }
                }
                """;

        mockMvc.perform(post("/api/v1/explain")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error_code", is("LLM_PROVIDER_ERROR")))
                .andExpect(jsonPath("$.message", containsString("Внешний сервис временно недоступен")));
    }

    @Test
    void testTranslateSuccess200() throws Exception {
        TranslationResponseDomain domain = new TranslationResponseDomain(
                "Привет, мир",
                "en",
                "ru",
                false
        );
        when(translateUseCase.translate(any())).thenReturn(domain);

        String json = """
                {
                  "text": "Hello world",
                  "source_language": "en",
                  "target_language": "ru"
                }
                """;

        mockMvc.perform(post("/api/v1/translate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.translated_text", is("Привет, мир")))
                .andExpect(jsonPath("$.source_language", is("en")))
                .andExpect(jsonPath("$.target_language", is("ru")))
                .andExpect(jsonPath("$.cached", is(false)));
    }

    @Test
    void testTranslateValidationErrorEmptyText400() throws Exception {
        String json = """
                {
                  "text": "   ",
                  "target_language": "ru"
                }
                """;

        mockMvc.perform(post("/api/v1/translate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code", is("INVALID_INPUT")));
    }

    @Test
    void translateTextLimitRejectsOversizeBeforeUseCase() throws Exception {
        for (int length : new int[]{5000, 5001}) {
            org.mockito.Mockito.clearInvocations(translateUseCase);
            String body = objectMapper.writeValueAsString(objectMapper.createObjectNode()
                    .put("text", "x".repeat(length)).put("target_language", "ru"));
            if (length == 5000) {
                when(translateUseCase.translate(any())).thenReturn(
                        new TranslationResponseDomain("ok", null, "ru", false));
                mockMvc.perform(post("/api/v1/translate").contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isOk());
                org.mockito.Mockito.verify(translateUseCase).translate(any());
            } else {
                mockMvc.perform(post("/api/v1/translate").contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error_code", is("INVALID_INPUT")));
                org.mockito.Mockito.verifyNoInteractions(translateUseCase);
            }
        }
    }

    @Test
    void testTranslateCircuitBreakerOpen502() throws Exception {
        CircuitBreaker cb = CircuitBreaker.ofDefaults("deepl");
        cb.transitionToOpenState();
        CallNotPermittedException openException = CallNotPermittedException.createCallNotPermittedException(cb);

        when(translateUseCase.translate(any())).thenThrow(openException);

        String json = """
                {
                  "text": "Hello world",
                  "target_language": "ru"
                }
                """;

        mockMvc.perform(post("/api/v1/translate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error_code", is("TRANSLATION_FAILED")))
                .andExpect(jsonPath("$.message", containsString("circuit breaker open")));
    }

    @Test
    void testHealthCheck200() throws Exception {
        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is("UP")))
                .andExpect(jsonPath("$.service", is("deep-reader-backend")))
                .andExpect(jsonPath("$.cache", is("CONNECTED")))
                .andExpect(jsonPath("$.timestamp", notNullValue()));
    }

    @Test
    void testHealthCheck503WhenDbDown() throws Exception {
        doThrow(new RuntimeException("Connection refused")).when(jdbcTemplate).execute(anyString());

        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status", is("DOWN")))
                .andExpect(jsonPath("$.cache", containsString("DISCONNECTED")));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "book_id,1,128", "selected_text,1,500", "current_sentence,1,2000", "target_language,2,10",
            "paragraph,0,4000", "chapter_context,0,2000", "sentences_before,0,1000", "sentences_after,0,1000"
    })
    void validatesEveryStringBoundary(String field, int minimum, int maximum) throws Exception {
        for (int length : new int[]{minimum, maximum, maximum + 1, minimum > 0 ? minimum - 1 : 0}) {
            org.mockito.Mockito.clearInvocations(explainUseCase);
            var body = validBody();
            var context = (tools.jackson.databind.node.ObjectNode) body.path("surrounding_context");
            if (field.startsWith("sentences_")) context.putArray(field).add("x".repeat(length));
            else if (field.equals("paragraph") || field.equals("chapter_context")) context.put(field, "x".repeat(length));
            else body.put(field, "x".repeat(length));
            when(explainUseCase.explain(any())).thenReturn(successDomain());
            boolean valid = length >= minimum && length <= maximum;
            mockMvc.perform(post("/api/v1/explain").contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().is(valid ? 200 : 400));
            if (valid) org.mockito.Mockito.verify(explainUseCase).explain(any());
            else org.mockito.Mockito.verifyNoInteractions(explainUseCase);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"book_id", "selected_text", "current_sentence", "surrounding_context"})
    void missingRequiredFieldNeverReachesUseCase(String field) throws Exception {
        var body = validBody();
        body.remove(field);
        mockMvc.perform(post("/api/v1/explain").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error_code", is("INVALID_INPUT")))
                .andExpect(jsonPath("$.message", not(emptyOrNullString())))
                .andExpect(jsonPath("$.timestamp", not(emptyOrNullString())))
                .andExpect(jsonPath("$.trace_id", not(emptyOrNullString())));
        org.mockito.Mockito.verifyNoInteractions(explainUseCase);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"sentences_before", "sentences_after"})
    void rejectsThirdContextSentence(String field) throws Exception {
        var body = validBody();
        var context = (tools.jackson.databind.node.ObjectNode) body.path("surrounding_context");
        context.putArray(field).add("one").add("two").add("three");
        mockMvc.perform(post("/api/v1/explain").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body))).andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(explainUseCase);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"book_id", "selected_text", "current_sentence", "surrounding_context", "target_language",
            "sentences_before", "sentences_after", "paragraph", "chapter_context"})
    void rejectsIncorrectFieldTypes(String field) throws Exception {
        var body = validBody();
        var context = (tools.jackson.databind.node.ObjectNode) body.path("surrounding_context");
        if (java.util.Set.of("sentences_before", "sentences_after", "paragraph", "chapter_context").contains(field)) context.put(field, 7);
        else body.put(field, 7);
        mockMvc.perform(post("/api/v1/explain").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))).andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(explainUseCase);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"sentences_before,0", "sentences_before,2", "sentences_after,0", "sentences_after,2"})
    void acceptsContextArrayBoundaries(String field, int count) throws Exception {
        var body = validBody();
        var array = ((tools.jackson.databind.node.ObjectNode) body.path("surrounding_context")).putArray(field);
        for (int i = 0; i < count; i++) array.add("sentence");
        when(explainUseCase.explain(any())).thenReturn(successDomain());
        mockMvc.perform(post("/api/v1/explain").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))).andExpect(status().isOk());
        org.mockito.Mockito.verify(explainUseCase).explain(any());
    }

    @Test
    void mapsAllInputFieldsAndDefaultsLanguage() throws Exception {
        var body = validBody();
        when(explainUseCase.explain(any())).thenReturn(successDomain());
        mockMvc.perform(post("/api/v1/explain").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))).andExpect(status().isOk());
        var captor = org.mockito.ArgumentCaptor.forClass(com.teamfourpixels.deepreaderbackend.domain.model.ExplainRequestDomain.class);
        org.mockito.Mockito.verify(explainUseCase).explain(captor.capture());
        var request = captor.getValue();
        org.assertj.core.api.Assertions.assertThat(request.bookId()).isEqualTo("book");
        org.assertj.core.api.Assertions.assertThat(request.selectedText()).isEqualTo("selection");
        org.assertj.core.api.Assertions.assertThat(request.currentSentence()).isEqualTo("sentence");
        org.assertj.core.api.Assertions.assertThat(request.targetLanguage()).isEqualTo("ru");
        org.assertj.core.api.Assertions.assertThat(request.surroundingContext().sentencesBefore()).containsExactly("before");
        org.assertj.core.api.Assertions.assertThat(request.surroundingContext().sentencesAfter()).containsExactly("after");
        org.assertj.core.api.Assertions.assertThat(request.surroundingContext().paragraph()).isEqualTo("paragraph");
        org.assertj.core.api.Assertions.assertThat(request.surroundingContext().chapterContext()).isEqualTo("chapter");
    }

    private tools.jackson.databind.node.ObjectNode validBody() {
        var body = objectMapper.createObjectNode().put("book_id", "book").put("selected_text", "selection")
                .put("current_sentence", "sentence");
        var context = body.putObject("surrounding_context");
        context.putArray("sentences_before").add("before");
        context.putArray("sentences_after").add("after");
        context.put("paragraph", "paragraph").put("chapter_context", "chapter");
        return body;
    }

    private ExplainResponseDomain successDomain() {
        return new ExplainResponseDomain("selection", "meaning", PhenomenonType.IDIOM, "explanation",
                StylisticColoring.INFORMAL, false, false, 1L);
    }

}
