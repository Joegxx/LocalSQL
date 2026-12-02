package io.github.joegxx.localsql.app;

import io.github.joegxx.localsql.rewrite.CustomFunctionRules;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Loads user function mappings from a YAML config fed to --function-map:
 *
 * <pre>
 * functions:
 *   # rename: the call becomes target(args...)
 *   my_size: array_length
 *   # template: {N} is replaced by the Nth argument
 *   next_friday: "date_add({0}, 7)"
 *   normalize_phone: "regexp_replace({0}, '[^0-9]', '', 'g')"
 * </pre>
 *
 * Values containing {N} placeholders become templates; everything else is a
 * plain rename. Templates are compiled to restricted IR here, at load time;
 * the rewrite pass applies them and the generator only serializes the result.
 */
public final class FunctionMapLoader {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\s*\\d+\\s*}");

    public record FunctionMap(Map<String, String> renames, Map<String, String> templates,
                              CustomFunctionRules rules) {}

    private FunctionMapLoader() {}

    public static FunctionMap load(Path file) throws IOException {
        if (!Files.exists(file)) {
            throw new IllegalArgumentException("function map config not found: " + file);
        }
        Object root;
        try (InputStream in = Files.newInputStream(file)) {
            root = new org.yaml.snakeyaml.Yaml().load(in);
        }
        if (!(root instanceof Map<?, ?> map) || !(map.get("functions") instanceof Map<?, ?> functions)) {
            throw new IllegalArgumentException("function map config requires a 'functions' mapping: " + file);
        }
        Map<String, String> renames = new LinkedHashMap<>();
        Map<String, String> templates = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : functions.entrySet()) {
            String name = String.valueOf(e.getKey()).trim();
            String value = e.getValue() == null ? "" : String.valueOf(e.getValue()).trim();
            if (name.isEmpty() || value.isEmpty()) {
                throw new IllegalArgumentException("function map entries must be name: mapping: " + file);
            }
            if (PLACEHOLDER.matcher(value).find()) templates.put(name.toLowerCase(java.util.Locale.ROOT), value);
            else renames.put(name.toLowerCase(java.util.Locale.ROOT), value);
        }
        CustomFunctionRules rules;
        try {
            rules = CustomFunctionRules.compile(renames, templates);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("invalid function map " + file + ": " + ex.getMessage(), ex);
        }
        return new FunctionMap(renames, templates, rules);
    }
}
