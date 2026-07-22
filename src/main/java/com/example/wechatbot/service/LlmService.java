package com.example.wechatbot.service;

import com.example.wechatbot.config.LlmProperties;
import com.example.wechatbot.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 大模型服务 —— 支持多轮对话 + Function Calling，内置重试与健康检查
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmService {

    private static final int MAX_RETRIES = 2;
    /** Function Calling 最大轮次（防止无限循环） */
    private static final int MAX_TOOL_ROUNDS = 3;

    private final LlmProperties llmProperties;
    private final ObjectMapper objectMapper;
    private final ConversationHistory conversationHistory;
    private final ToolRegistry toolRegistry;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /**
     * 多轮对话 —— 发送消息并获取回复（自动重试，支持 Function Calling）
     */
    public String chat(String userId, String userMessage) {
        if (!llmProperties.isEnabled()) {
            log.info("LLM 未启用");
            return null;
        }
        if (userMessage == null || userMessage.isBlank()) {
            return null;
        }

        conversationHistory.add(userId, "user", userMessage);

        String lastError = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                if (attempt > 0) {
                    long backoffMs = (long) Math.pow(2, attempt) * 1000; // 2s, 4s
                    log.info("LLM 重试第 {} 次 (等待 {}s)...", attempt, backoffMs / 1000);
                    Thread.sleep(backoffMs);
                }
                return doChatWithTools(userId, attempt);
            } catch (java.net.http.HttpTimeoutException e) {
                lastError = "超时(" + llmProperties.getTimeoutSeconds() + "s)";
                log.warn("LLM 超时 (attempt {}/{})", attempt + 1, MAX_RETRIES + 1);
            } catch (java.net.ConnectException e) {
                lastError = "无法连接 " + llmProperties.getBaseUrl();
                log.warn("LLM 连接失败 (attempt {}/{})", attempt + 1, MAX_RETRIES + 1);
            } catch (RateLimitException e) {
                lastError = "API 限流 — " + e.getMessage();
                log.warn("LLM 限流 (attempt {}/{})", attempt + 1, MAX_RETRIES + 1);
            } catch (Exception e) {
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
                log.warn("LLM 异常 (attempt {}/{}): {}", attempt + 1, MAX_RETRIES + 1, e.getMessage());
            }
        }

        log.error("❌ LLM 全部 {} 次尝试失败: {}", MAX_RETRIES + 1, lastError);
        return null;
    }

    /**
     * 执行 LLM 调用，支持 Function Calling 循环
     * <p>
     * 流程：
     * 1. 构建消息列表 + tools → 发送请求
     * 2. LLM 返回 tool_calls → 执行工具 → 将结果加入历史 → 回到步骤 1
     * 3. LLM 返回文本内容 → 保存到历史 → 返回给用户
     */
    private String doChatWithTools(String userId, int attempt) throws Exception {
        boolean hasTools = toolRegistry.hasTools();

        for (int toolRound = 0; toolRound <= MAX_TOOL_ROUNDS; toolRound++) {
            // 构建请求
            String url = llmProperties.getBaseUrl() + "/chat/completions";
            ObjectNode body = buildRequestBody(userId, hasTools);

            String bodyJson = objectMapper.writeValueAsString(body);

            if (toolRound > 0) {
                log.info("🔧 Function Calling 第 {} 轮...", toolRound);
            }

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(llmProperties.getTimeoutSeconds()))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + llmProperties.getApiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson))
                    .build();

            long start = System.currentTimeMillis();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            long elapsed = System.currentTimeMillis() - start;

            if (response.statusCode() == 200) {
                JsonNode json = objectMapper.readTree(response.body());
                JsonNode choices = json.path("choices");

                if (choices.isArray() && choices.size() > 0) {
                    JsonNode message = choices.get(0).path("message");

                    // === 检查是否有 tool_calls ===
                    JsonNode toolCallsNode = message.path("tool_calls");
                    if (hasTools && toolCallsNode.isArray() && toolCallsNode.size() > 0) {
                        JsonNode usage = json.path("usage");
                        log.info("🔧 LLM 请求工具调用 ({}ms, {} tokens, 轮次 {})",
                                elapsed, usage.path("total_tokens").asInt(0), toolRound);

                        // 存储 assistant 的 tool_calls 到历史
                        List<ConversationHistory.ToolCall> historyToolCalls = new ArrayList<>();
                        for (JsonNode tc : toolCallsNode) {
                            String tcId = tc.path("id").asText("");
                            String tcType = tc.path("type").asText("function");
                            String funcName = tc.path("function").path("name").asText("");
                            String funcArgs = tc.path("function").path("arguments").asText("");
                            historyToolCalls.add(new ConversationHistory.ToolCall(
                                    tcId, tcType, funcName, funcArgs));
                        }
                        conversationHistory.addAssistantToolCall(userId, historyToolCalls);

                        // 执行每个工具调用
                        for (ConversationHistory.ToolCall tc : historyToolCalls) {
                            String result = toolRegistry.execute(tc.getFunctionName(), tc.getFunctionArguments());
                            conversationHistory.addToolResult(userId, tc.getId(), result);
                        }

                        // 继续循环，将工具结果发送给 LLM
                        continue;
                    }

                    // === 文本回复（最终回复） ===
                    String content = message.path("content").asText("");

                    JsonNode usage = json.path("usage");
                    log.info("✅ LLM 回复 ({}ms, {} tokens, {}条历史, {}轮工具调用)",
                            elapsed, usage.path("total_tokens").asInt(0),
                            conversationHistory.getRecent(userId, 999).size(),
                            toolRound);

                    if (content != null && !content.isBlank()) {
                        content = content.replaceFirst("^\\s+", "");
                        conversationHistory.add(userId, "assistant", content);
                        log.info("💬 {}", content.length() > 150
                                ? content.substring(0, 150) + "..." : content);
                        return content;
                    }

                    String reasoning = message.path("reasoning_content").asText("");
                    if (!reasoning.isBlank()) {
                        log.warn("LLM content 为空，reasoning {} 字符 (max_tokens 不足?)", reasoning.length());
                    } else {
                        log.warn("LLM content 为空");
                    }
                    return null;
                }
                log.warn("LLM choices 为空");
                return null;
            }

            // HTTP 429 = 限流
            if (response.statusCode() == 429) {
                String retryAfter = response.headers().firstValue("Retry-After").orElse("未知");
                throw new RateLimitException("HTTP 429, Retry-After=" + retryAfter);
            }

            log.error("❌ LLM HTTP {} ({}ms): {}",
                    response.statusCode(), elapsed,
                    response.body().length() > 300
                            ? response.body().substring(0, 300) + "..." : response.body());
            return null;
        }

        log.error("❌ Function Calling 超过最大轮次 {}，强制终止", MAX_TOOL_ROUNDS);
        return null;
    }

    /**
     * 构建聊天请求 Body（包含消息历史和工具定义）
     */
    private ObjectNode buildRequestBody(String userId, boolean includeTools) {
        ArrayNode messages = objectMapper.createArrayNode();

        // 系统消息
        ObjectNode systemMsg = objectMapper.createObjectNode();
        systemMsg.put("role", "system");
        systemMsg.put("content", llmProperties.getSystemPrompt());
        messages.add(systemMsg);

        // 历史消息（包含 tool_calls 和 tool 结果）
        List<ConversationHistory.Message> history = conversationHistory.getRecent(userId, 30);
        for (ConversationHistory.Message msg : history) {
            ObjectNode msgNode = objectMapper.createObjectNode();
            msgNode.put("role", msg.getRole());

            // tool 消息：需要 tool_call_id
            if ("tool".equals(msg.getRole())) {
                msgNode.put("content", msg.getContent());
                if (msg.getToolCallId() != null) {
                    msgNode.put("tool_call_id", msg.getToolCallId());
                }
            }
            // assistant 消息可能带 tool_calls
            else if ("assistant".equals(msg.getRole()) && msg.getToolCalls() != null && !msg.getToolCalls().isEmpty()) {
                if (msg.getContent() != null) {
                    msgNode.put("content", msg.getContent());
                }
                ArrayNode tcArray = objectMapper.createArrayNode();
                for (ConversationHistory.ToolCall tc : msg.getToolCalls()) {
                    ObjectNode tcNode = objectMapper.createObjectNode();
                    tcNode.put("id", tc.getId());
                    tcNode.put("type", tc.getType());
                    ObjectNode funcNode = objectMapper.createObjectNode();
                    funcNode.put("name", tc.getFunctionName());
                    funcNode.put("arguments", tc.getFunctionArguments());
                    tcNode.set("function", funcNode);
                    tcArray.add(tcNode);
                }
                msgNode.set("tool_calls", tcArray);
            }
            // 普通消息
            else {
                msgNode.put("content", msg.getContent());
            }

            messages.add(msgNode);
        }

        // 构建完整请求体
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", llmProperties.getModel());
        body.put("max_tokens", llmProperties.getMaxTokens());
        body.put("temperature", llmProperties.getTemperature());
        body.set("messages", messages);

        // 添加工具定义
        if (includeTools) {
            List<Map<String, Object>> toolDefs = toolRegistry.getToolDefinitions();
            if (!toolDefs.isEmpty()) {
                ArrayNode toolsArray = objectMapper.valueToTree(toolDefs);
                body.set("tools", toolsArray);
                log.debug("已附加 {} 个工具定义", toolDefs.size());
            }
        }

        return body;
    }

    /**
     * 健康检查 —— 测试 API 连通性和认证
     *
     * @return 诊断结果 Map
     */
    public Map<String, Object> healthCheck() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", llmProperties.isEnabled());
        result.put("baseUrl", llmProperties.getBaseUrl());
        result.put("model", llmProperties.getModel());
        result.put("apiKeyPrefix", maskKey(llmProperties.getApiKey()));
        result.put("toolsRegistered", toolRegistry.toolCount());

        if (!llmProperties.isEnabled()) {
            result.put("status", "DISABLED");
            return result;
        }

        long start = System.currentTimeMillis();
        try {
            String url = llmProperties.getBaseUrl() + "/chat/completions";

            ObjectNode body = objectMapper.createObjectNode();
            body.put("model", llmProperties.getModel());
            body.put("max_tokens", 10);
            ArrayNode messages = objectMapper.createArrayNode();
            ObjectNode msg = objectMapper.createObjectNode();
            msg.put("role", "user");
            msg.put("content", "hi");
            messages.add(msg);
            body.set("messages", messages);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + llmProperties.getApiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            long elapsed = System.currentTimeMillis() - start;
            result.put("httpStatus", response.statusCode());
            result.put("latencyMs", elapsed);

            if (response.statusCode() == 200) {
                result.put("status", "OK");
                JsonNode json = objectMapper.readTree(response.body());
                JsonNode choices = json.path("choices");
                result.put("responsePreview", choices.isArray() && choices.size() > 0
                        ? choices.get(0).path("message").path("content").asText("").trim()
                        : "(empty)");
            } else {
                result.put("status", "API_ERROR");
                result.put("error", response.body().length() > 200
                        ? response.body().substring(0, 200) : response.body());
            }
        } catch (java.net.ConnectException e) {
            result.put("status", "UNREACHABLE");
            result.put("error", "无法连接: " + e.getMessage());
            result.put("latencyMs", System.currentTimeMillis() - start);
        } catch (java.net.http.HttpTimeoutException e) {
            result.put("status", "TIMEOUT");
            result.put("error", "连接超时");
            result.put("latencyMs", System.currentTimeMillis() - start);
        } catch (Exception e) {
            result.put("status", "ERROR");
            result.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            result.put("latencyMs", System.currentTimeMillis() - start);
        }

        return result;
    }

    public LlmProperties getLlmProperties() {
        return llmProperties;
    }

    public void clearHistory(String userId) {
        conversationHistory.clear(userId);
    }

    // ==================== 内部类 ====================

    /** API 限流异常 */
    static class RateLimitException extends Exception {
        RateLimitException(String message) { super(message); }
    }

    private String maskKey(String key) {
        if (key == null || key.length() <= 8) return "***";
        return key.substring(0, 4) + "****" + key.substring(key.length() - 4);
    }
}
