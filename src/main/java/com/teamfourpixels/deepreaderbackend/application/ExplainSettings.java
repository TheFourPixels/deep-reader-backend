package com.teamfourpixels.deepreaderbackend.application;

public record ExplainSettings(String provider, String modelVersion, String promptVersion,
                              int maxContextTokens, int modelContextWindow, int maxOutputTokens, double temperature) {
    public int inputBudget() {
        return Math.min(maxContextTokens, modelContextWindow - maxOutputTokens);
    }
}
