package com.teamfourpixels.deepreaderbackend.adapter.in.web;

import com.teamfourpixels.deepreaderbackend.adapter.in.web.dto.TranslateRequest;
import com.teamfourpixels.deepreaderbackend.adapter.in.web.dto.TranslateResponse;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationRequestDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.TranslationResponseDomain;
import com.teamfourpixels.deepreaderbackend.port.in.TranslateUseCase;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class TranslateController {


    private final TranslateUseCase translateUseCase;

    public TranslateController(TranslateUseCase translateUseCase) {
        this.translateUseCase = translateUseCase;
    }

    @PostMapping("/translate")
    public ResponseEntity<TranslateResponse> translate(@Valid @RequestBody TranslateRequest req) {

        TranslationRequestDomain domainRequest = new TranslationRequestDomain(
                req.text(),
                req.source_language(),
                req.target_language()
        );

        TranslationResponseDomain result = translateUseCase.translate(domainRequest);

        return ResponseEntity.ok(new TranslateResponse(
                result.translatedText(),
                result.sourceLanguage(),
                result.targetLanguage(),
                result.cached()
        ));
    }
}
