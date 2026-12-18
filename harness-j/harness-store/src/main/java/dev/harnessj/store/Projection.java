package dev.harnessj.store;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;

import java.util.ArrayList;
import java.util.List;

/**
 * 读取侧投影（filterCompacted + 孤儿剔除），InMemory 与 SQLite 共用。[OC message-v2.ts:520-576][JC §5.2]
 * 压缩后视图顺序：[compaction-user, summary, ...tail(旧近期)..., marker 之后的新消息]。
 */
public final class Projection {

    private Projection() {
    }

    public static List<Message> workingMemory(List<Message> all) {
        int marker = -1;
        Part.CompactionTask task = null;
        for (int i = all.size() - 1; i >= 0 && marker < 0; i--) {
            for (Part p : all.get(i).parts()) {
                if (p instanceof Part.CompactionTask ct && ct.completed()) {
                    marker = i;
                    task = ct;
                    break;
                }
            }
        }
        List<Message> out;
        if (marker < 0) {
            out = new ArrayList<>(all);
        } else {
            out = new ArrayList<>();
            out.add(all.get(marker));
            Message summary = null;
            int after = marker + 1;
            if (after < all.size() && all.get(after).summary()) {
                summary = all.get(after);
                out.add(summary);
                after++;
            }
            // tail：从 tailStartId 指向的消息到 marker 前（跳过更老的压缩残骸）。
            // 铁律：无 summary 顶上时（降级/无摘要服务）绝不清空 head——整段历史原样保留（t=0）。
            int t;
            if (summary == null) {
                t = 0;                       // 没有摘要替身，保留全部历史
            } else if (task.tailStartId() != null) {
                t = marker;                  // 找不到 tailStartId 时安全退化为空 tail
                for (int i = 0; i < marker; i++) {
                    if (all.get(i).id().equals(task.tailStartId())) {
                        t = i;
                        break;
                    }
                }
            } else {
                t = marker;                  // 有 summary 且 tailStartId=null：合法空 tail（全部已摘要）
            }
            for (int i = t; i < marker; i++) {
                Message m = all.get(i);
                if (m.summary() || hasCompaction(m)) continue;
                out.add(m);
            }
            // marker(+summary) 之后的新消息
            for (int i = after; i < all.size(); i++) {
                out.add(all.get(i));
            }
        }
        // 孤儿 observation 剔除：首条为无主 tool result → 左弹。
        while (!out.isEmpty() && out.get(0).isObservation()) {
            String cid = out.get(0).toolCallId();
            boolean hasCall = out.stream().filter(m -> m.role() == Message.Role.ASSISTANT)
                    .anyMatch(m -> m.toolCalls().stream().anyMatch(x -> x.callId().equals(cid)));
            if (!hasCall) out.remove(0);
            else break;
        }
        return out;
    }

    private static boolean hasCompaction(Message m) {
        return m.parts().stream().anyMatch(p -> p instanceof Part.CompactionTask);
    }
}
