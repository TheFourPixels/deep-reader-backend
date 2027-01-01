package com.teamfourpixels.deepreaderbackend.domain.service;

import com.teamfourpixels.deepreaderbackend.domain.exception.TextTooLongException;
import com.teamfourpixels.deepreaderbackend.domain.model.SurroundingContext;

import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

public class ContextTruncationService {
    public <T> T fit(SurroundingContext context, Function<SurroundingContext, T> render,
                     Predicate<T> fits) {
        List<String> before = context.sentencesBefore();
        List<String> after = context.sentencesAfter();
        String paragraph = context.paragraph();
        T result = render.apply(context);
        if (fits.test(result)) return result;

        result = render.apply(new SurroundingContext(before, after, paragraph, null));
        if (fits.test(result)) return result;

        while (before.size() > 1 || after.size() > 1) {
            if (before.size() > 1) {
                before = before.subList(1, before.size());
                result = render.apply(new SurroundingContext(before, after, paragraph, null));
                if (fits.test(result)) return result;
            }
            if (after.size() > 1) {
                after = after.subList(0, after.size() - 1);
                result = render.apply(new SurroundingContext(before, after, paragraph, null));
                if (fits.test(result)) return result;
            }
        }
        result = render.apply(new SurroundingContext(before, List.of(), paragraph, null));
        if (fits.test(result)) return result;
        result = render.apply(new SurroundingContext(List.of(), List.of(), paragraph, null));
        if (fits.test(result)) return result;
        result = render.apply(new SurroundingContext(List.of(), List.of(), null, null));
        if (fits.test(result)) return result;

        throw new TextTooLongException("Выделенный текст вместе с текущим предложением превышает допустимый лимит.");
    }
}
