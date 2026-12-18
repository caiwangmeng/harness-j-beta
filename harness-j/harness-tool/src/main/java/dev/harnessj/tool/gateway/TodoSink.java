package dev.harnessj.tool.gateway;

/**
 * Todo 持久化桥（store 层实现），保持 tool→store 不产生直接依赖。
 */
public interface TodoSink {
    void save(String sessionId, String todosJson);

    String load(String sessionId);
}
