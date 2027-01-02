package com.teamfourpixels.deepreaderbackend.adapter.out.translate;

import com.teamfourpixels.deepreaderbackend.domain.model.TranslationRequestDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationResponseDomain;
import com.teamfourpixels.deepreaderbackend.port.out.TranslationPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.ai.translator.provider", havingValue = "mock", matchIfMissing = true)
public class MockTranslationAdapter implements TranslationPort {


    @Override
    public TranslatedContent translate(TranslationRequestDomain request) {
        String sourceLanguage = request.sourceLanguage();
        return TranslatedContent.untimed(new TranslationResponseDomain(
                "[MOCK ПЕРЕВОД]: " + request.text(),
                sourceLanguage != null && !sourceLanguage.isBlank() ? sourceLanguage : null,
                request.targetLanguage(),
                false
        ));
    }
}
