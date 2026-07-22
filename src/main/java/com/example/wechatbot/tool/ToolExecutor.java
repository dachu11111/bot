package com.example.wechatbot.tool;

import java.util.Map;

/**
 * 工具执行器接口 —— 每个 Function Calling 工具实现此接口
 */
public interface ToolExecutor {

    /**
     * 获取工具定义（名称、描述、参数 Schema）
     */
    ToolDefinition getDefinition();

    /**
     * 执行工具
     *
     * @param arguments 参数 Map（从 LLM 传来的 JSON 解析）
     * @return 执行结果（JSON 字符串，会原样传给 LLM）
     */
    String execute(Map<String, Object> arguments);
}
