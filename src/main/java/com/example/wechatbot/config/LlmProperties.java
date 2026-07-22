package com.example.wechatbot.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 大模型 (LLM) 配置属性
 * <p>
 * 对应 application.yml 中 llm.* 配置项。
 * 支持任何 OpenAI 兼容的 API（如 SiliconFlow、DeepSeek、OpenAI 等）。
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "llm")
public class LlmProperties {

    /** 是否启用大模型回复（false 则回退到固定文本回复） */
    private boolean enabled = true;

    /** API 密钥 */
    private String apiKey = "";

    /** API 基础地址（OpenAI 兼容接口） */
    private String baseUrl = "https://api.siliconflow.cn/v1";

    /** 模型名称 */
    private String model = "Qwen/Qwen2.5-7B-Instruct";

    /** 系统提示词（设定 Bot 人设） */
    private String systemPrompt = "你是一个友好的微信助手，请用简洁、自然的中文回复用户。回答尽量控制在200字以内。";

    /** 请求超时时间（秒） */
    private int timeoutSeconds = 60;

    /** 最大 Token 数 */
    private int maxTokens = 1024;

    /** 温度参数 (0.0-2.0)，越高越随机 */
    private double temperature = 0.7;

    // ==================== 语音识别 (ASR) 配置 ====================

    /** 是否启用语音识别（收到语音消息自动转文字） */
    private boolean asrEnabled = true;

    /** ASR 模型名称 */
    private String asrModel = "FunAudioLLM/SenseVoiceSmall";

    // ==================== 语音合成 (TTS) 配置 ====================

    /** 是否启用语音合成回复（将文字回复转为语音发送） */
    private boolean ttsEnabled = false;

    /** TTS 模型名称 */
    private String ttsModel = "FunAudioLLM/CosyVoice2-0.5B";

    /** TTS 音色 (CosyVoice2 支持: alex, david, anna, bella 等) */
    private String ttsVoice = "FunAudioLLM/CosyVoice2-0.5B:alex";

    /** TTS 语速 (0.25-4.0) */
    private double ttsSpeed = 1.0;
}
