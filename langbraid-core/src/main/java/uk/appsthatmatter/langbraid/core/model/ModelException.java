package uk.appsthatmatter.langbraid.core.model;

/** A failed model call. {@code retryable} means the same request may succeed later. */
public class ModelException extends Exception {

    private static final long serialVersionUID = 1L;

    private final boolean retryable;

    public ModelException(String message, boolean retryable, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }
}
