package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.infrastructure.config.AiProperties;
import java.time.Duration;

final class TestAiSettings {
    private TestAiSettings() {}

    static AiProperties mock(int budget, String version) {
        return settings("mock", budget, version, null, null, Duration.ofSeconds(1));
    }

    static AiProperties python(String url, Duration timeout) {
        return settings("python", 4096, "v2", url, "stub-v1", timeout);
    }

    private static AiProperties settings(String provider, int budget, String version, String url,
                                         String model, Duration timeout) {
        return new AiProperties(new AiProperties.Llm(provider), new AiProperties.Translator("mock"),
                budget, 8192, 500, 0.2, version, new AiProperties.Python(url, model, Duration.ofSeconds(2), timeout),
                new AiProperties.Deepl(Duration.ofSeconds(3)));
    }
}
