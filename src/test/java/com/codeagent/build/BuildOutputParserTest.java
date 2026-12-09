package com.codeagent.build;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuildOutputParserTest {

    @Test
    void parsesJavacErrorAndWarning() {
        String out = """
                src/main/java/com/x/App.java:12: error: cannot find symbol
                    Foo f = new Foo();
                            ^
                src/main/java/com/x/App.java:20: warning: [deprecation] bar() is deprecated
                """;
        List<BuildOutputParser.Diagnostic> d = BuildOutputParser.parse(out);
        assertEquals(2, d.size());
        assertEquals("src/main/java/com/x/App.java", d.get(0).file());
        assertEquals(12, d.get(0).line());
        assertEquals("error", d.get(0).severity());
        assertTrue(d.get(0).message().startsWith("cannot find symbol"));
        assertEquals("warning", d.get(1).severity());
    }

    @Test
    void parsesMavenCompilerFormat() {
        String out = "[ERROR] /repo/src/main/java/A.java:[12,34] cannot find symbol\n"
                + "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.11.0:compile";
        List<BuildOutputParser.Diagnostic> d = BuildOutputParser.parse(out);
        assertEquals(1, d.size());
        assertEquals("/repo/src/main/java/A.java", d.get(0).file());
        assertEquals(12, d.get(0).line());
        assertEquals("cannot find symbol", d.get(0).message());
    }

    @Test
    void parsesTscFormat() {
        String out = "src/app.ts(7,5): error TS2322: Type 'string' is not assignable to type 'number'.\n"
                + "src/app.ts(9,1): warning TS6133: 'x' is declared but its value is never read.";
        List<BuildOutputParser.Diagnostic> d = BuildOutputParser.parse(out);
        assertEquals(2, d.size());
        assertEquals("src/app.ts", d.get(0).file());
        assertEquals(7, d.get(0).line());
        assertEquals("error", d.get(0).severity());
        assertTrue(d.get(0).message().contains("Type 'string'"));
        assertEquals("warning", d.get(1).severity());
    }

    @Test
    void parsesPytestAndGoFormats() {
        String out = """
                tests/test_app.py:12: AssertionError: assert 3 == 4
                pkg/calc/calc_test.go:15:9: undefined: Sum
                """;
        List<BuildOutputParser.Diagnostic> d = BuildOutputParser.parse(out);
        assertEquals(2, d.size());
        assertEquals("tests/test_app.py", d.get(0).file());
        assertEquals(12, d.get(0).line());
        assertTrue(d.get(0).message().contains("AssertionError"));
        assertEquals("pkg/calc/calc_test.go", d.get(1).file());
        assertEquals(15, d.get(1).line());
        assertEquals("undefined: Sum", d.get(1).message());
    }

    @Test
    void dedupesAndCapsDiagnostics() {
        String dup = "src/A.java:1: error: boom\nsrc/A.java:9: error: boom\n";
        assertEquals(1, BuildOutputParser.parse(dup).size());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 25; i++) {
            sb.append("src/A").append(i).append(".java:1: error: boom").append(i).append('\n');
        }
        List<BuildOutputParser.Diagnostic> d = BuildOutputParser.parse(sb.toString());
        assertEquals(BuildOutputParser.MAX_DIAGNOSTICS, d.size());
    }

    @Test
    void signatureStableAcrossLineAndDigitDrift() {
        String a = "src/A.java:12: error: expected 3 arguments but found 2";
        String b = "src/A.java:99: error: expected 5 arguments but found 4";
        assertEquals(BuildOutputParser.signature("Bash", a), BuildOutputParser.signature("Bash", b));
        String other = "src/B.java:12: error: expected 3 arguments but found 2";
        assertNotEquals(BuildOutputParser.signature("Bash", a), BuildOutputParser.signature("Bash", other));
        assertNull(BuildOutputParser.signature("Bash", ""));
    }

    @Test
    void renderIncludesSummaryAndSkipsWhenEmpty() {
        assertEquals("", BuildOutputParser.render(List.of()));
        List<BuildOutputParser.Diagnostic> d = new ArrayList<>();
        d.add(new BuildOutputParser.Diagnostic("src/A.java", 12, "error", "cannot find symbol"));
        String text = BuildOutputParser.render(d);
        assertTrue(text.startsWith("[诊断] 1 条"));
        assertTrue(text.contains("src/A.java:12 [error] cannot find symbol"));
        assertFalse(text.contains("--- stdout ---"));
    }
}
