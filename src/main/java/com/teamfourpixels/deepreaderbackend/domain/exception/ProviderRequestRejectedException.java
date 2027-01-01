package com.teamfourpixels.deepreaderbackend.domain.exception;

public final class ProviderRequestRejectedException extends ExternalProviderException {
    public ProviderRequestRejectedException(String provider) {
        super(provider, "Внешний сервис отклонил запрос.");
    }
}
