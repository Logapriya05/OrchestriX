package com.orchestrix.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class EmailAddressTest {

    @Test
    void surroundingSpacesAndCaseDoNotMatter() {
        assertThat(EmailAddress.canonical(" Asha.K+Test@Example.COM\t")).isEqualTo("asha.k+test@example.com");
        assertThat(EmailAddress.canonical("\u2003asha@example.com\u3000")).isEqualTo("asha@example.com");
    }

    @Test
    void applyingItAgainChangesNothingForAnyCharacter() {
        long changed = IntStream.rangeClosed(1, Character.MAX_CODE_POINT)
                .filter(c -> Character.isDefined(c) && Character.getType(c) != Character.SURROGATE)
                .mapToObj(Character::toString)
                .flatMap(c -> java.util.stream.Stream.of(c + "a@example.com", "a" + c + "@example.com", "a" + c + "b@example.com"))
                .map(EmailAddress::canonical)
                .filter(once -> !EmailAddress.canonical(once).equals(once))
                .count();
        assertThat(changed).isZero();
    }

    @Test
    void theLanguageOfTheServerDoesNotMatter() {
        Locale before = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"));
            assertThat(EmailAddress.canonical("ADMIN@EXAMPLE.COM")).isEqualTo("admin@example.com");
        } finally {
            Locale.setDefault(before);
        }
    }

    @Test
    void differentAddressesStayDifferent() {
        assertThat(EmailAddress.canonical("a.b@example.com")).isNotEqualTo(EmailAddress.canonical("ab@example.com"));
        assertThat(EmailAddress.canonical("ren\u00e9@example.com")).as("composed and decomposed accent")
                .isNotEqualTo(EmailAddress.canonical("rene\u0301@example.com"));
    }
}
