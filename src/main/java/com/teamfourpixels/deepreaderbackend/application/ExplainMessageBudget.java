package com.teamfourpixels.deepreaderbackend.application;

import com.teamfourpixels.deepreaderbackend.domain.model.ExplainRequestDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.SurroundingContext;
import com.teamfourpixels.deepreaderbackend.domain.service.ContextTruncationService;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort.Message;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

@Component
public class ExplainMessageBudget {
    private static final int CHAT_TEMPLATE_ALLOWANCE = 64;
    private static final SurroundingContext EMPTY = new SurroundingContext(null, null, null, null);
    private final ContextTruncationService truncation = new ContextTruncationService();
    private final ExplainPromptFactory prompts;
    private final int limit;

    public ExplainMessageBudget(ExplainPromptFactory prompts, ExplainSettings settings) {
        this.prompts = prompts;
        this.limit = settings.inputBudget();
        if (size(prompts.build(new ExplainRequestDomain("startup", "x", "x", EMPTY, "ru"), EMPTY)) > limit) {
            throw new IllegalArgumentException("app.ai: prompt templates do not fit the configured input budget");
        }
    }

    public List<Message> prepare(ExplainRequestDomain request) {
        return truncation.fit(request.surroundingContext(), candidate -> prompts.build(request, candidate), messages -> size(messages) <= limit);
    }

    public static int size(List<Message> messages) {
        return CHAT_TEMPLATE_ALLOWANCE + messages.stream()
                .mapToInt(message -> message.content().getBytes(StandardCharsets.UTF_8).length)
                .sum();
    }
}
