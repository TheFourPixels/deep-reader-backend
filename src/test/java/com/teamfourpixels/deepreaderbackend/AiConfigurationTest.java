package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.adapter.out.llm.MockLlmAdapter;
import com.teamfourpixels.deepreaderbackend.adapter.out.llm.PythonAiLlmAdapter;
import com.teamfourpixels.deepreaderbackend.adapter.out.translate.DeepLTranslationAdapter;
import com.teamfourpixels.deepreaderbackend.adapter.out.translate.MockTranslationAdapter;
import com.teamfourpixels.deepreaderbackend.application.ExplainMessageBudget;
import com.teamfourpixels.deepreaderbackend.application.ExplainPromptFactory;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.AiProperties;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.ExplainSettingsConfig;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.ResilienceConfig;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.RestClientConfig;
import com.teamfourpixels.deepreaderbackend.infrastructure.metrics.DeepReaderMetrics;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort;
import com.teamfourpixels.deepreaderbackend.port.out.TranslationPort;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class AiConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Providers.class)
            .withBean(ObjectMapper.class, JsonMapper::new)
            .withBean(DeepReaderMetrics.class, () -> new DeepReaderMetrics(new SimpleMeterRegistry()));

    @Test
    void mockNeedsNoExternalConfiguration() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(LlmPort.class).hasSingleBean(MockLlmAdapter.class)
                    .doesNotHaveBean(PythonAiLlmAdapter.class).doesNotHaveBean("pythonAiCircuitBreaker")
                    .doesNotHaveBean("deepLRequestFactory").hasSingleBean(MockTranslationAdapter.class);
        });
    }

    @Test
    void mockLlmCanUseDeeplIndependently() {
        runner.withPropertyValues("app.ai.translator.provider=deepl", "app.ai.deepl.api-key=dummy:fx")
                .run(context -> assertThat(context).hasSingleBean(MockLlmAdapter.class)
                        .hasSingleBean(TranslationPort.class).hasSingleBean(DeepLTranslationAdapter.class)
                        .doesNotHaveBean(MockTranslationAdapter.class));
    }

    @Test
    void defaultsAndEffectiveConnectTimeoutFollowSingleDeadline() {
        runner.run(context -> {
            var properties = context.getBean(AiProperties.class);
            assertThat(properties.python().deadline()).isEqualTo(Duration.ofSeconds(12));
            assertThat(properties.python().connectTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(properties.deepl().deadline()).isEqualTo(Duration.ofSeconds(3));
            assertThat(context).doesNotHaveBean("deepLRetry");
        });
        try (var client = RestClientConfig.createClient(Duration.ofSeconds(2), Duration.ofMillis(350))) {
            assertThat(client.connectTimeout()).contains(Duration.ofMillis(350));
            assertThat(client.followRedirects()).isEqualTo(java.net.http.HttpClient.Redirect.NEVER);
            assertThat(client.version()).isEqualTo(java.net.http.HttpClient.Version.HTTP_1_1);
        }
    }

    @ParameterizedTest
    @CsvSource({"0ms", "-1ms", "3001ms"})
    void rejectsInvalidDeeplDeadline(String deadline) {
        runner.withPropertyValues("app.ai.deepl.deadline=" + deadline)
                .run(context -> assertThat(context.getStartupFailure()).hasStackTraceContaining("app.ai.deepl.deadline"));
    }

    @ParameterizedTest
    @CsvSource({
            "app.ai.llm.provider=unknown, app.ai.llm.provider",
            "app.ai.llm.provider=python, app.ai.python.base-url",
            "app.ai.max-context-tokens=0, invalid prompt version or generation limits",
            "app.ai.max-output-tokens=9000, invalid prompt version or generation limits",
            "app.ai.temperature=NaN, invalid prompt version or generation limits",
            "app.ai.temperature=3, invalid prompt version or generation limits",
            "app.ai.prompt-version=v99, Missing explain prompt",
            "app.ai.max-context-tokens=10, prompt templates do not fit"
    })
    void rejectsInvalidConfiguration(String property, String error) {
        runner.withPropertyValues(property).run(context -> assertThat(context.getStartupFailure())
                .hasStackTraceContaining(error));
    }

    @ParameterizedTest
    @CsvSource({
            "app.ai.python.base-url=://invalid, app.ai.python.base-url",
            "app.ai.python.base-url=ftp://local, app.ai.python.base-url",
            "app.ai.python.base-url=http://localhost/invalid, app.ai.python.base-url",
            "app.ai.python.connect-timeout=0ms, connect timeout must be",
            "app.ai.python.deadline=-1s, connect timeout must be",
            "app.ai.python.model-version=, app.ai.python.model-version",
            "app.ai.python.connect-timeout=2001ms, connect timeout must be",
            "app.ai.python.deadline=12001ms, connect timeout must be"
    })
    void rejectsInvalidPythonSettings(String property, String error) {
        runner.withPropertyValues("app.ai.llm.provider=python", "app.ai.python.base-url=http://localhost",
                        "app.ai.python.model-version=stub")
                .withPropertyValues(property)
                .run(context -> assertThat(context.getStartupFailure()).hasStackTraceContaining(error));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AiProperties.class)
    @Import({RestClientConfig.class, ResilienceConfig.class, MockLlmAdapter.class, PythonAiLlmAdapter.class,
            MockTranslationAdapter.class, DeepLTranslationAdapter.class,
            ExplainSettingsConfig.class, ExplainPromptFactory.class, ExplainMessageBudget.class})
    static class Providers {}
}
