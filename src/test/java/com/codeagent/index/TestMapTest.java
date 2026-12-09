package com.codeagent.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestMapTest {

    @TempDir
    Path temp;

    private void write(String rel) throws Exception {
        Path f = temp.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.writeString(f, "x");
    }

    @Test
    void mapsJavaByMirrorAndTestRoot() throws Exception {
        write("src/main/java/com/x/Router.java");
        write("src/test/java/com/x/RouterTest.java");
        assertEquals(List.of("src/test/java/com/x/RouterTest.java"),
                TestMap.testsFor(temp, "src/main/java/com/x/Router.java"));

        write("src/main/java/com/x/Store.java");
        write("src/test/java/com/x/persistence/StoreTest.java");
        assertTrue(TestMap.testsFor(temp, "src/main/java/com/x/Store.java")
                .contains("src/test/java/com/x/persistence/StoreTest.java"));
        assertTrue(TestMap.testsFor(temp, "src/main/java/com/x/Missing.java").isEmpty());
    }

    @Test
    void mapsJsTsPythonGoConventions() throws Exception {
        write("web/src/api/client.ts");
        write("web/src/api/client.test.ts");
        assertEquals(List.of("web/src/api/client.test.ts"),
                TestMap.testsFor(temp, "web/src/api/client.ts"));

        write("pkg/mod.py");
        write("tests/test_mod.py");
        assertTrue(TestMap.testsFor(temp, "pkg/mod.py").contains("tests/test_mod.py"));

        write("internal/app.go");
        write("internal/app_test.go");
        assertEquals(List.of("internal/app_test.go"),
                TestMap.testsFor(temp, "internal/app.go"));

        write("internal/app_test.go");
        assertTrue(TestMap.testsFor(temp, "internal/app_test.go").isEmpty());
    }

    @Test
    void recommendsMavenTestCommandFromChangedFiles() throws Exception {
        write("pom.xml");
        write("mvnw");
        write("src/main/java/com/x/Router.java");
        write("src/test/java/com/x/RouterTest.java");
        String cmd = TestMap.verifyCommand(temp, List.of("src/main/java/com/x/Router.java"));
        assertEquals("./mvnw -q test -Dtest=RouterTest", cmd);

        String compile = TestMap.verifyCommand(temp, List.of("src/main/java/com/x/Unknown.java"));
        assertEquals("./mvnw -q compile", compile);
        assertNull(TestMap.verifyCommand(temp, List.of()));
        assertNull(TestMap.verifyCommand(temp, List.of("README.md")));
    }

    @Test
    void recommendsNodePythonGoCommands() throws Exception {
        write("package.json");
        write("src/a.ts");
        assertEquals("npm test", TestMap.verifyCommand(temp, List.of("src/a.ts")));

        Path py = temp.resolve("py");
        Files.createDirectories(py.resolve("tests"));
        write("py/pytest.ini");
        write("py/pkg/mod.py");
        write("py/tests/test_mod.py");
        assertEquals("python3 -m pytest tests/test_mod.py",
                TestMap.verifyCommand(py, List.of("pkg/mod.py")));

        Path go = temp.resolve("go");
        Files.createDirectories(go.resolve("internal"));
        write("go/go.mod");
        write("go/internal/app.go");
        assertEquals("go test ./...", TestMap.verifyCommand(go, List.of("internal/app.go")));
    }
}
