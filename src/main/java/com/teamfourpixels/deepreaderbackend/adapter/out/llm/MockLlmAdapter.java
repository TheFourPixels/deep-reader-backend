package com.teamfourpixels.deepreaderbackend.adapter.out.llm;

import com.teamfourpixels.deepreaderbackend.port.out.LlmPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.ai.llm.provider", havingValue = "mock", matchIfMissing = true)
public class MockLlmAdapter implements LlmPort {
    @Override
    public GeneratedContent generate(Generation request) {
        return GeneratedContent.untimed("""
                {
                  "contextual_meaning": "Тестовое значение",
                  "phenomenon_type": "literal_phrase",
                  "explanation": "Mock: демонстрационное объяснение.",
                  "stylistic_coloring": "neutral",
                  "spoiler_alert": false
                }
                """);
    }
}
