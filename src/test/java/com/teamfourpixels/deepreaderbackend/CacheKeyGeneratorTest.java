package com.teamfourpixels.deepreaderbackend;

import com.teamfourpixels.deepreaderbackend.domain.service.CacheKeyGenerator;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CacheKeyGeneratorTest {
    private final CacheKeyGenerator keys = new CacheKeyGenerator();

    @Test
    void generatesStableKeysThatFitExistingColumn() {
        assertThat(keys.hash("[\"explain-v2\",\"a|b\",\"c\"]")).hasSize(64)
                .isEqualTo(keys.hash("[\"explain-v2\",\"a|b\",\"c\"]"))
                .isNotEqualTo(keys.hash("[\"explain-v2\",\"a\",\"b|c\"]"));
        assertThat(keys.hash("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void keepsExistingTranslationNormalization() {
        assertThat(CacheKeyGenerator.normalizeTranslationText(" Ｈello\u200B   world\u00AD "))
                .isEqualTo("Hello world");
    }
}
