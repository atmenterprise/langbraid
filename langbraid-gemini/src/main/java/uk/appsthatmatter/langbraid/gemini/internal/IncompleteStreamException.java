package uk.appsthatmatter.langbraid.gemini.internal;

/** The connection ended before the response was complete. */
final class IncompleteStreamException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    IncompleteStreamException() {
        super("Gemini's response ended early");
    }
}
