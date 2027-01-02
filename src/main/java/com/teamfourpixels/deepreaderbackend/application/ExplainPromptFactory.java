package com.teamfourpixels.deepreaderbackend.application;

import com.teamfourpixels.deepreaderbackend.domain.model.ExplainRequestDomain;
import com.teamfourpixels.deepreaderbackend.domain.model.SurroundingContext;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort.Message;
import com.teamfourpixels.deepreaderbackend.port.out.LlmPort.Role;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
public class ExplainPromptFactory {
    private final ObjectMapper mapper;
    private final String version;
    private final String system;
    private final String user;

    public ExplainPromptFactory(ObjectMapper mapper, ExplainSettings settings) {
        this.mapper = mapper;
        this.version = settings.promptVersion();
        this.system = load("system");
        this.user = load("user");
    }

    public String version() {
        return version;
    }

    public List<Message> build(ExplainRequestDomain request, SurroundingContext context) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("selected_text", request.selectedText());
        data.put("current_sentence", request.currentSentence());
        if (!context.sentencesBefore().isEmpty()) {
            data.put("sentences_before", context.sentencesBefore());
        }
        if (!context.sentencesAfter().isEmpty()) {
            data.put("sentences_after", context.sentencesAfter());
        }
        if (context.paragraph() != null && !context.paragraph().equals(request.currentSentence())) {
            data.put("paragraph", context.paragraph());
        }
        if (context.chapterContext() != null) {
            data.put("chapter_context", context.chapterContext());
        }
        data.put("target_language", request.targetLanguage() == null
                ? "ru" : request.targetLanguage().toLowerCase(Locale.ROOT));
        return List.of(new Message(Role.SYSTEM, system),
                new Message(Role.USER, user + "\n" + mapper.writeValueAsString(data)));
    }

    private String load(String name) {
        String path = "prompts/explain/" + version + "/" + name + ".txt";
        try {
            String template = new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8).strip();
            if (template.isBlank()) {
                throw new IllegalStateException("Empty explain prompt: " + path);
            }
            return template;
        } catch (IOException ex) {
            throw new IllegalStateException("Missing explain prompt: " + path, ex);
        }
    }
}
