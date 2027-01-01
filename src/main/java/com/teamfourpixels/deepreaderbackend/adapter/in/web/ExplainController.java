package com.teamfourpixels.deepreaderbackend.adapter.in.web;

import com.teamfourpixels.deepreaderbackend.adapter.in.web.dto.ExplainRequest;
import com.teamfourpixels.deepreaderbackend.adapter.in.web.dto.ExplainResponse;
import com.teamfourpixels.deepreaderbackend.domain.model.*;
import com.teamfourpixels.deepreaderbackend.port.in.ExplainUseCase;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Locale;

@RestController
@RequestMapping("/api/v1")
public class ExplainController {


    private final ExplainUseCase explainUseCase;

    public ExplainController(ExplainUseCase explainUseCase) {
        this.explainUseCase = explainUseCase;
    }

    @PostMapping("/explain")
    public ResponseEntity<ExplainResponse> explain(@Valid @RequestBody ExplainRequest req) {

        ExplainRequestDomain domain = toDomain(req);
        ExplainResponseDomain result = explainUseCase.explain(domain);
        return ResponseEntity.ok(toResponse(result));
    }

    private ExplainRequestDomain toDomain(ExplainRequest req) {
        ExplainRequest.SurroundingContextDto ctxDto = req.surrounding_context();
        SurroundingContext ctx = new SurroundingContext(
                ctxDto.sentences_before() != null ? ctxDto.sentences_before() : List.of(),
                ctxDto.sentences_after()  != null ? ctxDto.sentences_after()  : List.of(),
                ctxDto.paragraph(),
                ctxDto.chapter_context()
        );
        return new ExplainRequestDomain(
                req.book_id(),
                req.selected_text(),
                req.current_sentence(),
                ctx,
                req.target_language() != null ? req.target_language() : "ru"
        );
    }

    private ExplainResponse toResponse(ExplainResponseDomain d) {
        return new ExplainResponse(
                d.selectedText(),
                d.contextualMeaning(),
                d.phenomenonType().name().toLowerCase(Locale.ROOT),
                d.explanation(),
                d.stylisticColoring().name().toLowerCase(Locale.ROOT),
                d.spoilerAlert(),
                d.cached(),
                d.processingTimeMs()
        );
    }
}
