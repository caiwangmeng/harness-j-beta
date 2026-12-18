package dev.harnessj.probe;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 契约层行为：注册表必须在「没有探针实现」的情况下安全空转（CR-11.2），且快照字段顺序稳定可 diff。
 */
class ProbeRegistryTest {

    private static ProbeSource src(String name, Map<String, Object> data) {
        return new ProbeSource() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public Map<String, Object> sample() {
                return data;
            }
        };
    }

    @Test
    void 无实现时注册也安全() {
        ProbeSource s = src("t-empty", Map.of(ProbeKeys.HEAP_USED, 1));
        assertNull(ProbeRegistry.register(s), "首次注册应无被替换者，实际=" + ProbeRegistry.named().keySet());
        try {
            assertEquals(1, ProbeRegistry.size(), "表里应有 1 个源，实际=" + ProbeRegistry.size());
            assertEquals(1, s.sample().get(ProbeKeys.HEAP_USED), "契约不得改写读数，实际=" + s.sample());
        } finally {
            assertSame(s, ProbeRegistry.unregister("t-empty"), "unregister 应返回被摘掉的源");
        }
        assertEquals(0, ProbeRegistry.size(), "摘除后应为空，实际=" + ProbeRegistry.named().keySet());
    }

    @Test
    void 同名注册替换旧源() {
        ProbeSource a = src("t-dup", Map.of("v", 1));
        ProbeSource b = src("t-dup", Map.of("v", 2));
        ProbeRegistry.register(a);
        try {
            assertSame(a, ProbeRegistry.register(b), "同名第二次注册应返回旧源（便于调用方判重）");
            assertEquals(1, ProbeRegistry.size(), "同名不得累加，实际=" + ProbeRegistry.size());
            assertEquals(2, ProbeRegistry.sources().get(0).sample().get("v"), "表里应留下新源");
        } finally {
            ProbeRegistry.unregister("t-dup");
        }
    }

    @Test
    void 空名与null必须被忽略() {
        assertNull(ProbeRegistry.register(null), "null 源应被忽略");
        assertNull(ProbeRegistry.register(src("  ", Map.of())), "空白 name 应被忽略");
        assertEquals(0, ProbeRegistry.size(), "脏数据不得进表，实际=" + ProbeRegistry.named().keySet());
    }

    @Test
    void 源列表按名字稳定排序() {
        ProbeRegistry.register(src("zeta", Map.of()));
        ProbeRegistry.register(src("alpha", Map.of()));
        ProbeRegistry.register(src("mid", Map.of()));
        try {
            List<String> names = ProbeRegistry.sources().stream().map(ProbeSource::name).toList();
            assertEquals(List.of("alpha", "mid", "zeta"), names, "快照字段顺序必须可 diff，实际=" + names);
        } finally {
            ProbeRegistry.unregister("zeta");
            ProbeRegistry.unregister("alpha");
            ProbeRegistry.unregister("mid");
        }
    }

    @Test
    void 返回的视图改动不影响注册表() {
        ProbeSource s = src("t-readonly", Map.of());
        ProbeRegistry.register(s);
        try {
            List<ProbeSource> view = ProbeRegistry.sources();
            view.add(src("ghost", Map.of()));      // sources() 是新列表，允许调用方自己排序/裁剪
            assertEquals(1, ProbeRegistry.size(), "改视图不得动到表，实际=" + ProbeRegistry.named().keySet());
            boolean threw = false;
            try {
                ProbeRegistry.named().put("ghost2", s);   // named() 是 Map.copyOf，必须不可变
            } catch (UnsupportedOperationException expected) {
                threw = true;
            }
            assertTrue(threw, "named() 必须返回不可变副本");
            assertEquals(1, ProbeRegistry.size(), "named() 被写穿的话表会变，实际=" + ProbeRegistry.size());
        } finally {
            ProbeRegistry.unregister("t-readonly");
        }
    }
}
