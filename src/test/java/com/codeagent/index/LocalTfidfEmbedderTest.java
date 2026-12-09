package com.codeagent.index;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalTfidfEmbedderTest {

    @Test
    void tokenizesCamelCaseAndChineseBigrams() {
        List<String> t = LocalTfidfEmbedder.tokenize("routeStrong 路由");
        assertTrue(t.contains("route"));
        assertTrue(t.contains("strong"));
        assertTrue(t.contains("路由"));
    }

    @Test
    void glossaryExpandsChineseConceptsToEnglishAndBack() {
        assertTrue(LocalTfidfEmbedder.tokenize("失败后重试三次").contains("retry"));
        assertTrue(LocalTfidfEmbedder.tokenize("retry the request").contains("重试"));
        assertTrue(LocalTfidfEmbedder.tokenize("会话超时").contains("session"));
        assertTrue(LocalTfidfEmbedder.tokenize("session timeout").contains("超时"));
        assertTrue(LocalTfidfEmbedder.tokenize("子 Agent 派发并发与结果汇总").contains("dispatch"));
        assertTrue(LocalTfidfEmbedder.tokenize("dispatch concurrent members").contains("派发"));
    }

    @Test
    void glossaryDoesNotFireOnUnrelatedText() {
        assertFalse(LocalTfidfEmbedder.tokenize("颜色主题").contains("retry"));
        assertFalse(LocalTfidfEmbedder.tokenize("hello world").contains("会话"));
    }
}
