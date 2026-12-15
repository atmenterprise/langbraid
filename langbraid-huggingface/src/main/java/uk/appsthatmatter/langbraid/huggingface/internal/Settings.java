package uk.appsthatmatter.langbraid.huggingface.internal;

/**
 * How every request from one model is configured.
 *
 * @param model the model ID, with the provider or policy after a colon if one was chosen
 * @param temperature null for the model's default
 * @param seed null for a random seed
 */
public record Settings(String model, Double temperature, Integer seed) {

    public static final String PROVIDER = "huggingface";
}
