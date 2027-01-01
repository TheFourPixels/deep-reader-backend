package com.teamfourpixels.deepreaderbackend.infrastructure.config;

import com.teamfourpixels.deepreaderbackend.domain.exception.EmptyAiResponseException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ExternalProviderException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderRequestRejectedException;
import com.teamfourpixels.deepreaderbackend.domain.exception.ProviderTimeoutException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class ResilienceConfig {

    @Bean("pythonAiCircuitBreaker")
    @ConditionalOnProperty(name = "app.ai.llm.provider", havingValue = "python")
    public CircuitBreaker pythonAiCircuitBreaker() {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50.0f)
                .waitDurationInOpenState(Duration.ofSeconds(15))
                .permittedNumberOfCallsInHalfOpenState(3)
                .recordExceptions(ExternalProviderException.class, ProviderTimeoutException.class)
                .ignoreExceptions(EmptyAiResponseException.class, ProviderRequestRejectedException.class)
                .build();
        return CircuitBreaker.of("python-ai-service", config);
    }

    @Bean("deepLCircuitBreaker")
    @ConditionalOnProperty(name = "app.ai.translator.provider", havingValue = "deepl")
    public CircuitBreaker deepLCircuitBreaker() {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50.0f)
                .waitDurationInOpenState(Duration.ofSeconds(10))
                .permittedNumberOfCallsInHalfOpenState(3)
                .recordExceptions(ExternalProviderException.class, ProviderTimeoutException.class)
                .ignoreExceptions(ProviderRequestRejectedException.class)
                .build();
        return CircuitBreaker.of("deepl", config);
    }

}
