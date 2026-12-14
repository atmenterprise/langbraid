package uk.appsthatmatter.langbraid.core;


/** What the model is told about a tool, and how safe the tool is to repeat. */
public record ToolSpec(
        String name, String description, String inputSchemaJson, ToolEffect effect) {}
