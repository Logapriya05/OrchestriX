package com.orchestrix.common;

/** Shortens text to a number of Java chars without cutting a character in half. */
public final class TextLimit {

    private TextLimit() {
    }

    /**
     * The first {@code max} chars of the text, or one less if the cut would fall inside an emoji or another
     * character that Java stores as two chars (a surrogate pair). Half a pair is not valid text: PostgreSQL
     * refuses its JSON escape in a jsonb column, and a text column gets a question mark instead.
     */
    public static String shorten(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        boolean insidePair = max > 0 && Character.isSurrogatePair(text.charAt(max - 1), text.charAt(max));
        return text.substring(0, insidePair ? max - 1 : max);
    }
}
