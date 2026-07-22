package com.example.wechatbot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具注册中心 —— 管理所有可用的 Function Calling 工具
 * <p>
 * 职责：
 * 1. 注册工具（ToolExecutor 实现类通过 @PostConstruct 注册）
 * 2. 生成 OpenAI 兼容的 tools 数组
 * 3. 分发并执行 LLM 请求的 function call
 */
@Slf4j
@Service
public class ToolRegistry {

    private final Map<String, ToolExecutor> executors = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;

    public ToolRegistry(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 注册一个工具
     */
    public void register(ToolExecutor executor) {
        String name = executor.getDefinition().getName();
        executors.put(name, executor);
        log.info("🔧 已注册工具: {} — {}", name, executor.getDefinition().getDescription());
    }

    /**
     * 获取所有工具定义（用于构建 LLM 请求的 tools 数组）
     */
    public List<Map<String, Object>> getToolDefinitions() {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (ToolExecutor executor : executors.values()) {
            tools.add(executor.getDefinition().toToolMap());
        }
        return tools;
    }

    /**
     * 执行工具调用
     *
     * @param functionName 函数名称
     * @param arguments    JSON 参数字符串
     * @return 工具执行结果（JSON 字符串）
     */
    public String execute(String functionName, String arguments) {
        ToolExecutor executor = executors.get(functionName);
        if (executor == null) {
            String error = "{\"error\": \"未知工具: " + functionName + "\"}";
            log.warn("❌ 工具未注册: {}", functionName);
            return error;
        }

        try {
            JsonNode argsNode = objectMapper.readTree(arguments);
            @SuppressWarnings("unchecked")
            Map<String, Object> argsMap = objectMapper.convertValue(argsNode, Map.class);
            log.info("🔧 执行工具: {} 参数: {}", functionName, argsMap);
            String result = executor.execute(argsMap);
            log.info("✅ 工具执行完成: {} → {}", functionName,
                    result.length() > 100 ? result.substring(0, 100) + "..." : result);
            return result;
        } catch (Exception e) {
            String error = "{\"error\": \"工具执行失败: " + e.getMessage() + "\"}";
            log.error("❌ 工具执行异常: {} — {}", functionName, e.getMessage());
            return error;
        }
    }

    /**
     * 检查工具是否存在
     */
    public boolean hasTools() {
        return !executors.isEmpty();
    }

    /**
     * 获取已注册工具数量
     */
    public int toolCount() {
        return executors.size();
    }
}
