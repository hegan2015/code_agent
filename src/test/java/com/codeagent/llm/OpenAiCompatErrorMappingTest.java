package com.codeagent.llm;

import com.codeagent.error.ErrorCode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiCompatErrorMappingTest {

    private HttpServer server;
    private volatile int status;
    private volatile String body;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void arrearsBadRequestIsPermanentRejection() {
        status = 400;
        body = "{\"error\":{\"message\":\"Access denied, please make sure your account is in good standing. "
                + "For further information, see https://help.aliyun.com/zh/model-studio/error-code#overdue-payment\","
                + "\"type\":\"Arrearage\",\"code\":\"Arrearage\"}}";

        assertThatThrownBy(() -> model().call(List.of(ChatMessage.user("hi")), null, null))
                .isInstanceOfSatisfying(ModelException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.E_MODEL_REJECTED);
                    assertThat(e.code().recoverable()).isFalse();
                    assertThat(e.getMessage()).contains("HTTP 400").contains("欠费");
                });
    }

    @Test
    void otherClientErrorIsPermanentRejection() {
        status = 404;
        body = "{\"error\":{\"message\":\"model not found\"}}";

        assertThatThrownBy(() -> model().call(List.of(ChatMessage.user("hi")), null, null))
                .isInstanceOfSatisfying(ModelException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.E_MODEL_REJECTED);
                    assertThat(e.getMessage()).contains("HTTP 404");
                });
    }

    @Test
    void serverErrorStaysRetryableTimeout() {
        status = 502;
        body = "upstream unavailable";

        assertThatThrownBy(() -> model().call(List.of(ChatMessage.user("hi")), null, null))
                .isInstanceOfSatisfying(ModelException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.E_MODEL_TIMEOUT);
                    assertThat(e.code().recoverable()).isTrue();
                });
    }

    @Test
    void rateLimitKeepsItsOwnCode() {
        status = 429;
        body = "{\"error\":{\"message\":\"rate limited\"}}";

        assertThatThrownBy(() -> model().call(List.of(ChatMessage.user("hi")), null, null))
                .isInstanceOfSatisfying(ModelException.class, e ->
                        assertThat(e.code()).isEqualTo(ErrorCode.E_MODEL_RATE_LIMIT));
    }

    private OpenAiCompatChatModel model() {
        return new OpenAiCompatChatModel("test-model",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "test-key", 8000, false);
    }
}
