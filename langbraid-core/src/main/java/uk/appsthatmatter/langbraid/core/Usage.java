package uk.appsthatmatter.langbraid.core;


/** Tokens used by one call. {@code inputTokens} includes tokens read from or written to a cache. */
public record Usage(long inputTokens, long outputTokens) {}
