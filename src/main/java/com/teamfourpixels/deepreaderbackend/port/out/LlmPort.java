package com.teamfourpixels.deepreaderbackend.port.out;

import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;

public interface LlmPort {
    GeneratedContent generate(Generation request);

    enum Role { SYSTEM, USER }

    record Message(Role role, String content) {}

    record GeneratedContent(String content, OptionalLong deadlineNanos) {
        public static GeneratedContent timed(String content, long deadlineNanos) {
            return new GeneratedContent(content, OptionalLong.of(deadlineNanos));
        }

        public static GeneratedContent untimed(String content) {
            return new GeneratedContent(content, OptionalLong.empty());
        }
    }

    record Generation(UUID requestId, List<Message> messages, double temperature, int maxTokens) {
        public Generation {
            messages = List.copyOf(messages);
        }
    }
}
