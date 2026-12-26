package dev.iridis.shaderpack.pack;

import java.util.List;

/**
 * Configurable OptiFine/Iris shader option discovered in {@code #define} or {@code const} lines.
 */
public record ShaderOption(
    String name,
    Kind kind,
    String defaultValue,
    List<String> allowedValues,
    String comment
) {
    public enum Kind {
        BOOLEAN_DEFINE,
        VALUE_DEFINE,
        CONST_VALUE
    }

    public ShaderOption {
        allowedValues = allowedValues == null ? List.of() : List.copyOf(allowedValues);
        comment = comment == null ? "" : comment;
    }
}
