package com.codeagent.web;

import com.codeagent.agent.SessionEventBus;
import com.codeagent.config.AppProps;
import com.codeagent.store.SessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SseHubReplayTest {

    @TempDir
    Path temp;

    static final class CaptureEmitter extends SseEmitter {
        final List<String> sent = Collections.synchronizedList(new ArrayList<>());

        CaptureEmitter() {
            super(0L);
        }

        @Override
        public void send(SseEventBuilder builder) {
            StringBuilder sb = new StringBuilder();
            for (ResponseBodyEmitter.DataWithMediaType d : builder.build()) {
                sb.append(d.getData());
            }
            sent.add(sb.toString());
        }

        @Override
        public void send(Object object) {
            sent.add(String.valueOf(object));
        }
    }

    static final class TestHub extends SseHub {
        final List<CaptureEmitter> emitters = new ArrayList<>();

        TestHub(SessionEventBus bus, SessionStore store) {
            super(bus, store);
        }

        @Override
        protected SseEmitter newEmitter() {
            CaptureEmitter e = new CaptureEmitter();
            emitters.add(e);
            return e;
        }
    }

    @Test
    void fullAndTailReplayDedupProgressAndAttachLegacyChanges() throws Exception {
        Path ws = temp.resolve("workspace");
        Files.createDirectories(ws);
        AppProps props = new AppProps();
        props.setHome(temp.resolve("home").toString());
        props.setWorkspace(ws.toString());
        SessionStore store = new SessionStore(props);
        String id = "s_replay0001";
        Path project = store.projectDir(ws.toString());
        Files.createDirectories(project);
        String traj = String.join("\n",
                "{\"seq\":1,\"ts\":\"t\",\"event\":\"session_start\",\"workspace\":\"" + ws + "\",\"mode\":\"ASK\",\"model\":\"m\"}",
                "{\"seq\":2,\"ts\":\"t\",\"event\":\"subagent_progress\",\"task_id\":\"A\",\"state\":\"old\"}",
                "{\"seq\":3,\"ts\":\"t\",\"event\":\"tool_result\",\"change\":{\"path\":\"src/A.java\",\"kind\":\"modified\"}}",
                "{\"event\":\"subagent_progress\",\"seq\":4,\"task_id\":\"A\",\"state\":\"new\"}",
                "{\"seq\":5,\"ts\":\"t\",\"event\":\"result\",\"text\":\"done\"}",
                "{\"seq\":6,\"ts\":\"t\",\"event\":\"subagent_progress\",\"task_id\":\"B\",\"state\":\"only\"}",
                "{\"seq\":7,\"ts\":\"t\",\"event\":\"message\",\"role\":\"assistant\",\"content\":\"hi\"}",
                "") + "\n";
        Files.writeString(project.resolve(id + ".jsonl"), traj);

        TestHub hub = new TestHub(new SessionEventBus(), store);
        hub.open(id, null, List.of(), List.of());
        assertTrue(hub.emitters.get(0).sent.stream()
                .anyMatch(x -> x.contains("replay_notice") && x.contains("\"source\":\"session_file\"")));
        // old A dropped, new A kept, B kept
        long progressAOld = hub.emitters.get(0).sent.stream().filter(x -> x.contains("state\":\"old")).count();
        long progressANew = hub.emitters.get(0).sent.stream().filter(x -> x.contains("state\":\"new")).count();
        assertEquals(0, progressAOld);
        assertEquals(1, progressANew);
        assertTrue(hub.emitters.get(0).sent.stream().anyMatch(x -> x.contains("state\":\"only")));
        // legacy result got changed_files attached
        assertTrue(hub.emitters.get(0).sent.stream().anyMatch(x -> x.contains("src/A.java")
                && x.contains("changed_files") && x.contains("f5")));
        // notice total: 7 lines - (2 progress dedup) => 5? progress A (2->1), B(1) => total 7-1=6
        assertTrue(hub.emitters.get(0).sent.stream().anyMatch(x -> x.contains("replay_notice") && x.contains("\"total\":6")));

        // tail after seq 3 => only seq 4..7 (seq4 progress A, 5 result, 6 progress B, 7 message)
        hub.open(id, "f3", List.of(), List.of());
        CaptureEmitter tail = hub.emitters.get(1);
        assertEquals(1, tail.sent.stream().filter(x -> x.contains("state\":\"new")).count());
        assertEquals(0, tail.sent.stream().filter(x -> x.contains("src/A.java") && x.contains("changed_files")).count());
        assertTrue(tail.sent.stream().anyMatch(x -> x.contains("replay_notice") && x.contains("\"tail\":true")
                && x.contains("\"from\":3") && x.contains("\"total\":4")));
        assertTrue(tail.sent.stream().anyMatch(x -> x.contains("id:f4")));
        assertTrue(tail.sent.stream().noneMatch(x -> x.contains("id:f3")));

        // tail at last seq => zero frames, total 0
        hub.open(id, "f7", List.of(), List.of());
        CaptureEmitter empty = hub.emitters.get(2);
        assertTrue(empty.sent.stream().anyMatch(x -> x.contains("replay_notice") && x.contains("\"total\":0")));
        assertTrue(empty.sent.stream().noneMatch(x -> x.contains("id:f")));

        hub.detach(id);
    }
}
