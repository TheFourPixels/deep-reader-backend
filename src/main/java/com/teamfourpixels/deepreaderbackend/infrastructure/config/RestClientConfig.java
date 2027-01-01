package com.teamfourpixels.deepreaderbackend.infrastructure.config;

import org.springframework.context.annotation.Configuration;
import java.net.http.HttpClient;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
public class RestClientConfig {
    public static void configureRetryPolicy() {
        System.setProperty("jdk.httpclient.enableAllMethodRetry", "false");
        System.setProperty("jdk.httpclient.disableRetryConnect", "true");
    }

    public static HttpClient createClient(Duration connectTimeout, Duration deadline) {
        return HttpClient.newBuilder()
                .connectTimeout(connectTimeout.compareTo(deadline) < 0 ? connectTimeout : deadline)
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }
}
