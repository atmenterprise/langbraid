package uk.appsthatmatter.langbraid.core.journal;

/** A store could not read or write a journal, for example because its database is down. */
public class RunStoreException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RunStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
