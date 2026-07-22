package com.example.wechatbot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * 工具/函数定义 —— 描述一个可供 LLM 调用的函数
 * <p>
 * 遵循 OpenAI Function Calling 规范：
 * <pre>{@code
 * {
 *   "type": "function",
 *   "function": {
 *     "name": "get_weather",
 *     "description": "查询指定城市的天气",
 *     "parameters": {
 *       "type": "object",
 *       "properties": {
 *         "city": { "type": "string", "description": "城市名称" }
 *       },
 *       "required": ["city"]
 *     }
 *   }
 * }
 * }</pre>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ToolDefinition {

    /** 函数名称（LLM 通过此名称调用） */
    private String name;

    /** 函数描述（帮助 LLM 理解何时调用） */
    private String description;

    /** 参数 JSON Schema */
    private JsonNode parameters;

    /**
     * 构建为 OpenAI 兼容的 tool JSON 节点
     */
    public Map<String, Object> toToolMap() {
        return Map.of(
                "type", "function",
                "function", Map.of(
                        "name", name,
                        "description", description,
                        "parameters", parameters
                )
        );
    }
}
