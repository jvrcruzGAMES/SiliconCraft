package games.jvrcruz.siliconcraft;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

class DocumentationChapterExamplesTest {
    static Path latestDocsDir() throws Exception {
        String latest = JsonParser.parseString(Files.readString(Path.of("docs/versions.json")))
                .getAsJsonObject()
                .get("latest")
                .getAsString();
        return Path.of("docs/versions", latest, "docs");
    }

    @Test
    void assemblyChapterSourcesAssemble() throws Exception {
        try (var files = Files.list(latestDocsDir().resolve("assembly/examples"))) {
            for (Path file : files.filter(path -> path.toString().endsWith(".asm")).sorted().toList()) {
                var result = TestScc.assembleFile(file);
                assertTrue(result.success(), () -> file + ": " + result.errors());
            }
        }
    }

    @Test
    void n2ChapterSourcesAndProjectsCompile() throws Exception {
        Path directory = latestDocsDir().resolve("n-language/n2/examples");
        try (var files = Files.list(directory)) {
            for (Path file : files.sorted().toList()) {
                if (Files.isDirectory(file)) {
                    var result = TestScc.compileN2Project(file, "main.n2");
                    assertTrue(result.success(), () -> file + ": " + result.errors());
                } else if (file.toString().endsWith(".n2")) {
                    var result = TestScc.compileN2File(file);
                    assertTrue(result.success(), () -> file + ": " + result.errors());
                }
            }
        }
    }
}
