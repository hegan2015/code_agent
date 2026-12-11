package com.codeagent.agent;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentSessionQueueTest {

    @Test
    void editingPreservesIdentityOrderAndPriority() {
        AgentSession session = session();
        AgentSession.UserInput first = add(session, "first", false);
        AgentSession.UserInput second = add(session, "second", true);

        AgentSession.UserInput updated = session.updateQueued(second.id(), "second edited");

        assertEquals(second.id(), updated.id());
        assertEquals("second edited", updated.text());
        assertEquals(true, updated.highPriority());
        assertEquals(List.of("first", "second edited"), session.queue.stream().map(AgentSession.UserInput::text).toList());
        assertEquals(List.of(first.id(), second.id()), session.queue.stream().map(AgentSession.UserInput::id).toList());
        assertEquals(List.of("NORMAL", "HIGH"), session.queuedMessages().stream().map(item -> item.get("priority")).toList());
    }

    @Test
    void editingRejectsBlankTextAndMissingId() {
        AgentSession session = session();
        AgentSession.UserInput input = add(session, "original", false);

        assertThrows(IllegalArgumentException.class, () -> session.updateQueued(input.id(), "  \n"));
        assertNull(session.updateQueued("missing", "replacement"));
        assertEquals("original", session.queuedMessages().getFirst().get("text"));
    }

    @Test
    void promotingQueuedMessageKeepsIdentityAndOrder() {
        AgentSession session = session();
        AgentSession.UserInput first = add(session, "first", false);
        AgentSession.UserInput second = add(session, "second", false);

        AgentSession.UserInput promoted = session.promoteQueued(second.id());

        assertSame(second, promoted);
        assertTrue(promoted.highPriority());
        assertEquals(List.of(first.id(), second.id()), session.queue.stream().map(AgentSession.UserInput::id).toList());
        assertEquals(List.of("NORMAL", "HIGH"), session.queuedMessages().stream().map(item -> item.get("priority")).toList());
        assertSame(second, session.promoteQueued(second.id()));
        assertNull(session.promoteQueued("missing"));
    }

    @Test
    void receiptInputsAreInternalHighPriorityAndSnapshotFlagged() {
        AgentSession session = session();
        AgentSession.UserInput receipt = AgentSession.UserInput.receipt("[子任务 task_1 回执]\n{}");
        session.queue.add(receipt);

        assertTrue(receipt.internal());
        assertTrue(receipt.highPriority());
        Map<String, Object> item = session.queuedMessages().getFirst();
        assertEquals(true, item.get("internal"));
        assertEquals("HIGH", item.get("priority"));
    }

    @Test
    void queuedImagesSurviveEditAndPromotion() {
        AgentSession session = session();
        List<String> images = List.of("data:image/png;base64,aGk=");
        AgentSession.UserInput input = AgentSession.UserInput.queued("看图", false, images);
        session.queue.add(input);
        assertEquals(images, input.images());

        session.updateQueued(input.id(), "看图（改）");
        session.promoteQueued(input.id());
        assertEquals(images, input.images(), "编辑/插队不得丢图片");
        assertTrue(input.highPriority());
        assertEquals(List.of(), AgentSession.UserInput.receipt("回执").images());
    }

    private static AgentSession session() {
        return new AgentSession("s_test", Path.of("."), "local-stub");
    }

    private static AgentSession.UserInput add(AgentSession session, String text, boolean high) {
        AgentSession.UserInput input = AgentSession.UserInput.queued(text, high, List.of());
        session.queue.add(input);
        return input;
    }
}
