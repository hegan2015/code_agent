package com.codeagent.build;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 验证失败根因归类：按优先级给出可行动的定向修复提示。 */
class FailureTriageTest {

    @Test
    void commandNotFoundHasPriority() {
        var r = FailureTriage.classify("./run.sh", "bash: ./run.sh: Permission denied (command not found)");
        assertEquals("command_not_found", r.kind());
        assertTrue(r.hint().contains("PATH"));
    }

    @Test
    void permissionDependencyTimeoutTestCompileAndOther() {
        var perm = FailureTriage.classify("cat /root/x", "cat: /root/x: Permission denied");
        assertEquals("permission", perm.kind());
        assertTrue(perm.hint().contains("权限"));

        var dep = FailureTriage.classify("./mvnw -o test",
                "[ERROR] Failed to execute goal: Could not resolve dependencies for project x");
        assertEquals("dependency", dep.kind());
        assertTrue(dep.hint().contains("依赖"));

        var timeout = FailureTriage.classify("./mvnw test", "Error: command timed out after 120000ms");
        assertEquals("timeout", timeout.kind());
        assertTrue(timeout.hint().contains("缩小范围"));

        var test = FailureTriage.classify("./mvnw test",
                "Tests run: 10, Failures: 2, Errors: 0, Skipped: 0\n[ERROR] Failed tests:\n  FooTest.bar");
        assertEquals("test", test.kind());
        assertTrue(test.hint().contains("断言"));

        var compile = FailureTriage.classify("./mvnw -o -q compile",
                "[ERROR] /ws/src/A.java:[12,5] cannot find symbol\n  symbol: method foo()");
        assertEquals("compile", compile.kind());
        assertTrue(compile.hint().contains("file:line"));

        var other = FailureTriage.classify("echo hi", "something odd happened");
        assertEquals("other", other.kind());
        assertFalse(other.hint().isBlank());
    }
}
