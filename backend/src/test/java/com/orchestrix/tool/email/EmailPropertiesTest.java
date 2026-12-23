package com.orchestrix.tool.email;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;

class EmailPropertiesTest {

    private static final URI URL = URI.create("https://mail.test");

    @Test
    void switchedOnWithoutRecipientsRefusesToStart() {
        assertThatThrownBy(() -> new EmailProperties(true, "a@b.test", List.of(" "), URL))
                .hasMessageContaining("ALLOWED_RECIPIENTS");
        assertThatCode(() -> new EmailProperties(false, null, null, null)).doesNotThrowAnyException();
    }
}
