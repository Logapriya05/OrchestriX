package com.orchestrix.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TextLimitTest {

    @ParameterizedTest(name = "\"{0}\" to {1} chars")
    @CsvSource({
            "abc,   3, abc",      // fits exactly
            "abcd,  3, abc",
            "தமிழ்,  2, தம",       // one char each, so an ordinary cut
            "a😀,    3, a😀",      // the emoji fits exactly
            "a😀b,   3, a😀",      // cut right after the emoji
            "a😀b,   2, a",       // cut in the middle of it
            "a😀b,   1, a",       // cut right before it
            "😀😀,   3, 😀",
            "😀,     1, ''",
            "😀,     0, ''"})
    void cutsBetweenCharactersNeverInsideOne(String text, int max, String expected) {
        assertThat(TextLimit.shorten(text, max)).isEqualTo(expected);
    }
}
