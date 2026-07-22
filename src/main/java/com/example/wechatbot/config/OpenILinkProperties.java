package com.example.wechatbot.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * OpenILink Bot 配置属性
 * <p>
 * 对应 application.yml 中 openilink.* 和 bot.* 配置项
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "openilink")
public class OpenILinkProperties {

    /** 是否启用 Bot */
    private boolean enabled = true;

    /** iLink 服务基础地址 */
    private String baseUrl = "https://ilinkai.weixin.qq.com";

    /** Bot Token — 扫码登录后获取 */
    private String botToken;

    /** Bot ID — 扫码登录后获取 */
    private String ilinkBotId;

    /** 长轮询超时（毫秒） */
    private int longPollingTimeoutMs = 35000;

    /** 失败后重试间隔（秒） */
    private int retryIntervalSeconds = 5;

    /** 最大连续失败次数 */
    private int maxFailureCount = 3;

    /** 会话过期暂停分钟数 */
    private int pauseOnSessionExpiredMinutes = 60;
}
