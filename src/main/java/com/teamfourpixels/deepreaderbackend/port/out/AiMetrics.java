package com.teamfourpixels.deepreaderbackend.port.out;

public interface AiMetrics {
    void incrementRequest(String endpoint);

    void recordError(String errorCode, String provider);
}
