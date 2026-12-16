package com.codeagent.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmbiguityDetectorTest {

    @Test
    void vagueTargetAsksForMissingTarget() {
        List<AmbiguityDetector.Ambiguity> list = AmbiguityDetector.detect("帮我优化一下", List.of());
        assertEquals(1, list.size());
        assertEquals("missing_target", list.get(0).code());
        assertTrue(list.get(0).options().size() >= 2);
    }

    @Test
    void pronounWithoutPathOrFocusAsksForReference() {
        List<AmbiguityDetector.Ambiguity> list = AmbiguityDetector.detect("帮我改它", List.of());
        assertTrue(list.stream().anyMatch(a -> "missing_reference".equals(a.code())));

        List<AmbiguityDetector.Ambiguity> withPath = AmbiguityDetector.detect("帮我改它成 Foo.java", List.of());
        assertTrue(withPath.stream().noneMatch(a -> "missing_reference".equals(a.code())));

        List<AmbiguityDetector.Ambiguity> withFocus = AmbiguityDetector.detect("帮我改它", List.of("src/A.java"));
        assertTrue(withFocus.stream().noneMatch(a -> "missing_reference".equals(a.code())));
    }

    @Test
    void vagueIrreversibleAsksForScope() {
        List<AmbiguityDetector.Ambiguity> list = AmbiguityDetector.detect("把它删掉", List.of());
        assertTrue(list.stream().anyMatch(a -> "irreversible_scope".equals(a.code())));

        List<AmbiguityDetector.Ambiguity> explicit = AmbiguityDetector.detect("把 src/Foo.java 删掉", List.of());
        assertTrue(explicit.stream().noneMatch(a -> "irreversible_scope".equals(a.code())));
    }

    @Test
    void concreteRequestProducesNoAmbiguity() {
        assertTrue(AmbiguityDetector.detect("修复登录接口的鉴权问题", List.of()).isEmpty());
        assertTrue(AmbiguityDetector.detect("   ", List.of()).isEmpty());
    }
}
