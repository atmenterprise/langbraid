package uk.appsthatmatter.langbraid.core;


/** A complete model response. {@code model} is the model that actually answered. */
public record ChatResponse(Message message, StopReason stopReason, Usage usage, String model) {}
