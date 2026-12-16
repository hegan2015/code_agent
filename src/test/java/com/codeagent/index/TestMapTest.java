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

    @Test
    void infersRustDotnetRubyPhpAndMake() throws Exception {
        Path rust = temp.resolve("rust");
        Files.createDirectories(rust.resolve("src"));
        Files.writeString(rust.resolve("Cargo.toml"), "x");
        Files.writeString(rust.resolve("src/main.rs"), "fn main(){}");
        assertEquals("cargo test", TestMap.verifyCommand(rust, List.of("src/main.rs")));

        Path dotnet = temp.resolve("dotnet");
        Files.createDirectories(dotnet);
        Files.writeString(dotnet.resolve("App.csproj"), "x");
        Files.writeString(dotnet.resolve("Program.cs"), "x");
        assertEquals("dotnet test", TestMap.verifyCommand(dotnet, List.of("Program.cs")));

        Path ruby = temp.resolve("ruby");
        Files.createDirectories(ruby.resolve("spec"));
        Files.writeString(ruby.resolve("Gemfile"), "x");
        Files.writeString(ruby.resolve("app.rb"), "x");
        assertEquals("bundle exec rspec", TestMap.verifyCommand(ruby, List.of("app.rb")));

        Path php = temp.resolve("php");
        Files.createDirectories(php);
        Files.writeString(php.resolve("artisan"), "x");
        Files.writeString(php.resolve("app.php"), "x");
        assertEquals("php artisan test", TestMap.verifyCommand(php, List.of("app.php")));

        Path make = temp.resolve("make");
        Files.createDirectories(make);
        Files.writeString(make.resolve("Makefile"), "build:\n\t@true\ntest:\n\t@true\n");
        Files.writeString(make.resolve("main.c"), "int main(){}");
        assertEquals("make test", TestMap.verifyCommand(make, List.of("main.c")));
    }

    @Test
    void nodePackageManagerAndTestScriptVariants() throws Exception {
        Path pnpm = temp.resolve("pnpm");
        Files.createDirectories(pnpm.resolve("src"));
        Files.writeString(pnpm.resolve("package.json"), "{}");
        Files.writeString(pnpm.resolve("pnpm-lock.yaml"), "x");
        Files.writeString(pnpm.resolve("src/a.ts"), "x");
        assertEquals("pnpm test", TestMap.verifyCommand(pnpm, List.of("src/a.ts")));

        Path yarn = temp.resolve("yarn");
        Files.createDirectories(yarn.resolve("src"));
        Files.writeString(yarn.resolve("package.json"), "{}");
        Files.writeString(yarn.resolve("yarn.lock"), "x");
        Files.writeString(yarn.resolve("src/a.ts"), "x");
        assertEquals("yarn test", TestMap.verifyCommand(yarn, List.of("src/a.ts")));

        Path vitest = temp.resolve("vitest");
        Files.createDirectories(vitest.resolve("src"));
        Files.writeString(vitest.resolve("package.json"),
                "{\"scripts\":{\"test\":\"vitest run\"}}");
        Files.writeString(vitest.resolve("src/a.ts"), "x");
        assertEquals("npx vitest run", TestMap.verifyCommand(vitest, List.of("src/a.ts")));

        Path none = temp.resolve("none");
        Files.createDirectories(none.resolve("src"));
        Files.writeString(none.resolve("package.json"),
                "{\"scripts\":{\"test\":\"echo \\\"Error: no test specified\\\" && exit 1\"}}");
        Files.writeString(none.resolve("src/a.ts"), "x");
        assertNull(TestMap.verifyCommand(none, List.of("src/a.ts")));
    }
}
