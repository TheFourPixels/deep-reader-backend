package com.teamfourpixels.deepreaderbackend.infrastructure.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.time.Duration;
import java.util.Set;

@ConfigurationProperties("app.ai")
public record AiProperties(
        @DefaultValue Llm llm, @DefaultValue Translator translator,
        @DefaultValue("4096") int maxContextTokens,
        @DefaultValue("8192") int modelContextWindow,
        @DefaultValue("500") int maxOutputTokens,
        @DefaultValue("0.2") double temperature,
        @DefaultValue("v2") String promptVersion,
        @DefaultValue Python python, @DefaultValue Deepl deepl) {

    public AiProperties {
        if (!Set.of("mock", "python").contains(llm.provider())) {
            throw new IllegalArgumentException("app.ai.llm.provider: expected mock or python");
        }
        if (!Set.of("mock", "deepl").contains(translator.provider())) {
            throw new IllegalArgumentException("app.ai.translator.provider: expected mock or deepl");
        }
        if (maxContextTokens <= 0 || maxContextTokens > 65536 || maxOutputTokens <= 0 || maxOutputTokens > 65536
                || modelContextWindow <= maxOutputTokens || !Double.isFinite(temperature)
                || temperature < 0 || temperature > 2 || !promptVersion.matches("v[1-9][0-9]*")) {
            throw new IllegalArgumentException("app.ai: invalid prompt version or generation limits");
        }
        if ("python".equals(llm.provider())) {
            python.validate();
        }
    }

    public String modelVersion() {
        return "python".equals(llm.provider()) ? python.modelVersion() : "mock-v1";
    }

    public record Llm(@DefaultValue("mock") String provider) {}

    public record Translator(@DefaultValue("mock") String provider) {}

    public record Python(String baseUrl, String modelVersion,
                         @DefaultValue("2s") Duration connectTimeout,
                         @DefaultValue("12s") Duration deadline) {
        private void validate() {
            URI uri;
            try {
                uri = URI.create(baseUrl == null ? "" : baseUrl);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("app.ai.python.base-url: expected HTTP(S) origin");
            }
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getPort() > 65535 || uri.getPort() == 0
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
                throw new IllegalArgumentException("app.ai.python.base-url: expected HTTP(S) origin");
            }
            if (modelVersion == null || !modelVersion.matches("[A-Za-z0-9._-]{1,64}")) {
                throw new IllegalArgumentException("app.ai.python.model-version: expected deployment identifier");
            }
            if (invalidTimeout(connectTimeout, Duration.ofSeconds(2)) || invalidTimeout(deadline, Duration.ofSeconds(12))) {
                throw new IllegalArgumentException("app.ai.python: connect timeout must be 1ms..2s and deadline 1ms..12s");
            }
        }

        private static boolean invalidTimeout(Duration timeout, Duration maximum) {
            return timeout == null || timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.compareTo(maximum) > 0;
        }
    }

    public record Deepl(@DefaultValue("3s") Duration deadline) {
        public Deepl {
            if (deadline == null || deadline.compareTo(Duration.ofMillis(1)) < 0 || deadline.compareTo(Duration.ofSeconds(3)) > 0) {
                throw new IllegalArgumentException("app.ai.deepl.deadline: expected 1ms..3s");
            }
        }
    }
}
