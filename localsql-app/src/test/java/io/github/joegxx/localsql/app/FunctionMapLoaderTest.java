package io.github.joegxx.localsql.app;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FunctionMapLoaderTest {

    @Test
    void splitsRenamesAndTemplates() throws Exception {
        Path yaml = Files.createTempFile("fmap", ".yaml");
        Files.writeString(yaml, """
                functions:
                  my_size: array_length
                  next_friday: "date_add({0}, 7)"
                  normalize_phone: "regexp_replace({0}, '[^0-9]', '', 'g')"
                """);

        FunctionMapLoader.FunctionMap fm = FunctionMapLoader.load(yaml);
        assertEquals(Map.of("my_size", "array_length"), fm.renames());
        assertEquals(2, fm.templates().size());
        assertTrue(fm.templates().containsKey("next_friday"));
        assertTrue(fm.templates().containsKey("normalize_phone"));
        assertEquals(java.util.Set.of("my_size", "next_friday", "normalize_phone"), fm.rules().names());
    }

    @Test
    void rejectsMissingFileAndEmptyValues() throws Exception {
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> FunctionMapLoader.load(Path.of("/definitely/not/functions.yaml")));
        assertTrue(missing.getMessage().contains("not found"));

        Path empty = Files.createTempFile("fmap", ".yaml");
        Files.writeString(empty, "functions:\n  fn: \"\"\n");
        assertThrows(IllegalArgumentException.class, () -> FunctionMapLoader.load(empty));
    }

    @Test
    void rejectsUnsupportedTemplateSyntaxAtLoadTime() throws Exception {
        Path bad = Files.createTempFile("fmap", ".yaml");
        Files.writeString(bad, "functions:\n  bad_fn: \"CASE WHEN {0} THEN 1 ELSE 0 END\"\n");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> FunctionMapLoader.load(bad));
        assertTrue(ex.getMessage().contains("cannot be compiled"), ex.getMessage());
        assertTrue(ex.getMessage().contains("bad_fn"), ex.getMessage());
    }
}
