package com.teamfourpixels.deepreaderbackend.infrastructure.config;

import com.teamfourpixels.deepreaderbackend.application.ExplainSettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ExplainSettingsConfig {
    @Bean
    ExplainSettings explainSettings(AiProperties properties) {
        return new ExplainSettings(properties.llm().provider(), properties.modelVersion(), properties.promptVersion(),
                properties.maxContextTokens(), properties.modelContextWindow(), properties.maxOutputTokens(),
                properties.temperature());
    }
}
