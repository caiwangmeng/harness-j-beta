package dev.harnessj.schema;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MessageJsonTest {

    @Test
    void roundTripsAllPartTypes() {
        Message m = new Message("x", Message.Role.ASSISTANT, null,
                List.of(new Part.Text("hi", false), new Part.Reasoning("r", 1, 2),
                        new Part.ToolCallPart("c", "bash", "{\"a\":1}", new Part.ToolState.Completed(5, 7L, "out")),
                        new Part.StepFinish(new Message.Usage(1, 2, 3, 4, 5), "sha"),
                        new Part.CompactionTask(true, false, true, "t1")),
                new Message.Usage(9, 8, 7, 6, 5), "tool-calls", true, 123);
        Message back = MessageJson.fromJson(MessageJson.toJson(m));
        assertEquals(m, back, "所有字段与 5 类 part 无损往返");
    }

    @Test
    void observationCarriesToolCallId() {
        Message o = Message.observation("o", "call_9", "result");
        assertEquals("call_9", MessageJson.fromJson(MessageJson.toJson(o)).toolCallId());
    }
}
