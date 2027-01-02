package com.teamfourpixels.deepreaderbackend.application;

import com.teamfourpixels.deepreaderbackend.domain.exception.EmptyAiResponseException;
import com.teamfourpixels.deepreaderbackend.domain.model.PhenomenonType;
import com.teamfourpixels.deepreaderbackend.domain.model.StylisticColoring;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.util.Locale;

@Component
public class ExplainResultParser {
    private final ObjectReader reader;

    public ExplainResultParser(ObjectMapper mapper) {
        this.reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    Result parse(String content) {
        if (content == null || content.isBlank()) throw invalid();
        try {
            JsonNode root = reader.readTree(content);
            if (!root.isObject() || !root.path("spoiler_alert").isBoolean()
                    || root.path("spoiler_alert").booleanValue()) throw invalid();
            return new Result(text(root, "contextual_meaning"),
                    enumeration(PhenomenonType.class, text(root, "phenomenon_type")),
                    text(root, "explanation"),
                    enumeration(StylisticColoring.class, text(root, "stylistic_coloring")));
        } catch (JacksonException | IllegalArgumentException ex) {
            throw invalid();
        }
    }

    Result parseCached(String content) {
        if (content.isBlank()) throw invalid();
        try {
            JsonNode root = reader.readTree(content);
            if (!root.isObject()) throw invalid();
            return new Result(text(root, "contextualMeaning"),
                    PhenomenonType.valueOf(text(root, "phenomenonType")), text(root, "explanation"),
                    StylisticColoring.valueOf(text(root, "stylisticColoring")));
        } catch (JacksonException | IllegalArgumentException ex) {
            throw invalid();
        }
    }

    private static String text(JsonNode root, String name) {
        JsonNode value = root.path(name);
        if (!value.isString() || value.asString().isBlank()) throw invalid();
        return value.asString();
    }

    private static <E extends Enum<E>> E enumeration(Class<E> type, String value) {
        E result = Enum.valueOf(type, value.toUpperCase(Locale.ROOT));
        if (!result.name().toLowerCase(Locale.ROOT).equals(value)) throw invalid();
        return result;
    }

    private static EmptyAiResponseException invalid() {
        return new EmptyAiResponseException("Не удалось получить корректное объяснение без спойлеров.");
    }

    record Result(String contextualMeaning, PhenomenonType phenomenonType,
                  String explanation, StylisticColoring stylisticColoring) {}
}
