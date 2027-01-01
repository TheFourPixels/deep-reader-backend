package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.domain.service.CacheKeyGenerator;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.AiProperties;
import com.teamfourpixels.deepreaderbackend.infrastructure.config.RestClientConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(AiProperties.class)
public class DeepReaderBackendApplication {

    @Bean
    CacheKeyGenerator cacheKeyGenerator() {
        return new CacheKeyGenerator();
    }

    public static void main(String[] args) {
        RestClientConfig.configureRetryPolicy();
        SpringApplication.run(DeepReaderBackendApplication.class, args);
    }
}
