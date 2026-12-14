package uk.appsthatmatter.langbraid.core;


/** Identifies a model, for example {@code anthropic} and {@code claude-opus-5-5}. */
public record ModelInfo(String provider, String model) {}
