package uk.appsthatmatter.langbraid.core.run;

import java.util.Objects;
import java.util.UUID;

/** Identifies one run. */
public record RunId(String value) {

    public RunId {
        Objects.requireNonNull(value, "value");
    }

    public static RunId random() {
        return new RunId(UUID.randomUUID().toString());
    }

    @Override
    public String toString() {
        return value;
    }
}
