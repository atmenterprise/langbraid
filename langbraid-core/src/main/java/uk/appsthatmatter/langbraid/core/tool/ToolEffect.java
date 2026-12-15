package uk.appsthatmatter.langbraid.core.tool;

/** What may happen if a tool runs twice with the same arguments. */
public enum ToolEffect {
    /** Nothing: the tool only reads. */
    READ_ONLY,
    /** Nothing more than running once, if it is given the same idempotency key. */
    IDEMPOTENT,
    /** The effect may happen twice, such as a second payment. */
    SIDE_EFFECT
}
