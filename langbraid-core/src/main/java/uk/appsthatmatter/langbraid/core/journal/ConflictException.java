package uk.appsthatmatter.langbraid.core.journal;

import uk.appsthatmatter.langbraid.core.run.RunId;

/** Something else has written to the same run. */
public class ConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ConflictException(RunId run, long expected, long actual) {
        super("Run " + run + " has " + actual + " journal entries, not " + expected);
    }
}
