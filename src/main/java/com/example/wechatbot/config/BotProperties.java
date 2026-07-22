package com.example.wechatbot.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Bot 自动回复配置
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "bot")
public class BotProperties {

    /** 固定回复文本 */
    private String replyText = "你好！我已收到你的消息。\n这是来自 OpenILink Bot 的自动回复。";

    /** 大模型失败时是否使用固定回复兜底（false = 失败时静默不回复） */
    private boolean fallbackEnabled = false;

    /** 是否打印消息到控制台 */
    private boolean logMessageToConsole = true;

    /** 是否发送"正在输入"状态 */
    private boolean sendTyping = true;

    /**
     * 语音回复模式：
     * <ul>
     *   <li><b>voice-only</b> — 仅当收到语音消息时才回复语音（默认）</li>
     *   <li><b>always</b> — 每条文字回复都附带一条语音</li>
     *   <li><b>never</b> — 从不发送语音回复</li>
     * </ul>
     */
    private String voiceReplyMode = "voice-only";

    /** 音频 URL 的 base 前缀（如 http://192.168.0.111:8899），手机需要能访问这个地址 */
    private String audioBaseUrl = "http://localhost:8899";
}
