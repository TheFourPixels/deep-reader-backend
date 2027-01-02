package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.adapter.out.llm.MockLlmAdapter;
import com.teamfourpixels.deepreaderbackend.adapter.out.llm.PythonAiLlmAdapter;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DeepReaderBackendApplicationTests {

    @Autowired
    private MockMvc mockMvc;

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Test
    void testContextLoadsAndHealthEndpointWorks() throws Exception {
        mockMvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is("UP")))
                .andExpect(jsonPath("$.service", is("deep-reader-backend")))
                .andExpect(jsonPath("$.active_llm_provider", is("MockLlmAdapter")));
    }

    @Test
    void testExplainEndToEndWithMockLlmAdapter() throws Exception {
        String requestJson = """
                {
                  "book_id": "test-book-uuid",
                  "selected_text": "cold day in April",
                  "current_sentence": "It was a bright cold day in April, and the clocks were striking thirteen.",
                  "surrounding_context": {
                    "sentences_before": ["The hallway smelt of boiled cabbage."],
                    "sentences_after": ["Winston Smith slipped quickly through the glass doors."],
                    "paragraph": "Full paragraph text.",
                    "chapter_context": "Chapter 1"
                  },
                  "target_language": "ru"
                }
                """;

        mockMvc.perform(post("/api/v1/explain")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.selected_text", is("cold day in April")))
                .andExpect(jsonPath("$.phenomenon_type", notNullValue()))
                .andExpect(jsonPath("$.explanation", containsString("Mock")))
                .andExpect(jsonPath("$.cached", is(false)));

        mockMvc.perform(post("/api/v1/explain")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached", is(true)));
    }

    @Test
    void testTranslateEndToEndWithMockTranslationAdapter() throws Exception {
        String requestJson = """
                {
                  "text": "The sky was dark",
                  "source_language": "en",
                  "target_language": "ru"
                }
                """;

        mockMvc.perform(post("/api/v1/translate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.translated_text", containsString("[MOCK ПЕРЕВОД]")))
                .andExpect(jsonPath("$.cached", is(false)));

        mockMvc.perform(post("/api/v1/translate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cached", is(true)));
    }

    @Test
    void mockTranslationWithoutSourceOmitsUnknownLanguageOnMissAndHit() throws Exception {
        String requestJson = """
                {"text":"unknown-source-example","target_language":"ru"}
                """;

        mockMvc.perform(post("/api/v1/translate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source_language").doesNotExist())
                .andExpect(jsonPath("$.cached", is(false)));

        mockMvc.perform(post("/api/v1/translate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source_language").doesNotExist())
                .andExpect(jsonPath("$.cached", is(true)));
    }

    @Test
    void mockModeServesAllRoutesOverHttpWithoutExternalAdapters(CapturedOutput output) throws Exception {
        assertThat(context.getBeansOfType(MockLlmAdapter.class)).hasSize(1);
        assertThat(context.getBeansOfType(PythonAiLlmAdapter.class)).isEmpty();
        assertThat(context.containsBean("deepLRequestFactory")).isFalse();

        String marker = "private-mock-smoke-22ce";
        try (HttpClient client = HttpClient.newHttpClient()) {
            var health = client.send(request("/api/v1/health").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(health.statusCode()).isEqualTo(200);
            assertThat(health.body()).contains("MockLlmAdapter");
            var explain = send(client, "/api/v1/explain", """
                    {"book_id":"smoke", "selected_text":"%s", "current_sentence":"The test passed.",
                     "surrounding_context":{"paragraph":null,"chapter_context":null}}
                    """.formatted(marker));
            assertThat(explain.statusCode()).isEqualTo(200);
            assertThat(explain.body()).contains(marker, "literal_phrase");
            var translate = send(client, "/api/v1/translate", """
                    {"text":"%s","source_language":null,"target_language":"ru"}
                    """.formatted(marker));
            assertThat(translate.statusCode()).isEqualTo(200);
            assertThat(translate.body()).contains(marker, "translated_text");
        }
        assertThat(output.getAll()).doesNotContain(marker);
    }

    private HttpRequest.Builder request(String route) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + route)).timeout(Duration.ofSeconds(5));
    }

    private HttpResponse<String> send(HttpClient client, String route, String json) throws Exception {
        return client.send(request(route).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
