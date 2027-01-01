package com.teamfourpixels.deepreaderbackend.port.out;

import com.teamfourpixels.deepreaderbackend.domain.model.TranslationRequestDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationResponseDomain;

import java.util.OptionalLong;

public interface TranslationPort {

    TranslatedContent translate(TranslationRequestDomain request);

    record TranslatedContent(TranslationResponseDomain response, OptionalLong deadlineNanos) {
        public static TranslatedContent timed(TranslationResponseDomain response, long deadlineNanos) {
            return new TranslatedContent(response, OptionalLong.of(deadlineNanos));
        }

        public static TranslatedContent untimed(TranslationResponseDomain response) {
            return new TranslatedContent(response, OptionalLong.empty());
        }
    }
}
