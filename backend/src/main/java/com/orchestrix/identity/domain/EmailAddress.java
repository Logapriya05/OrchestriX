package com.orchestrix.identity.domain;

import java.util.Locale;

/**
 * The one rule for when two emails mean the same account. Accounts are stored in this form, and sign-in, the
 * sign-in limit and member lookup all use it. The database only compares the result exactly, so its locale
 * plays no part.
 */
public final class EmailAddress {

    private EmailAddress() {
    }

    /**
     * Without surrounding spaces and in lower case. Applying it twice changes nothing. It does not apply Unicode
     * normalization, because that could turn two existing accounts into one.
     */
    public static String canonical(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }
}
