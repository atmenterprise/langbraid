package uk.appsthatmatter.langbraid.anthropic.internal;

/** The connection ended before the response was complete. */
final class IncompleteStreamException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    IncompleteStreamException(Throwable cause) {
        super("Claude's response ended early", cause);
    }
}
