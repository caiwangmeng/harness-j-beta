package dev.harnessj.tool.gateway;

import java.util.List;

/**
 * 提问网关：tool 层不依赖 permission 模块，由装配层桥接 QuestionManager。[JC 分层单向]
 */
public interface QuestionGateway {

    /**
     * 阻塞等待人类回答；被拒/超时抛 InterruptedException。
     */
    List<String> ask(String requestId, String sessionId, String questionsJson) throws InterruptedException;
}
