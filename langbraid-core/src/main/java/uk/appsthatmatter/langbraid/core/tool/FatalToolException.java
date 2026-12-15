package uk.appsthatmatter.langbraid.core.tool;

/** Thrown by a tool to fail the whole run instead of reporting an error to the model. */
public class FatalToolException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public FatalToolException(String message, Throwable cause) {
        super(message, cause);
    }
}
