package com.example.wechatbot.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenILink SDK 配置类
 * <p>
 * 在此初始化 OpenILink SDK 的核心客户端实例。
 * <p>
 * 当 openilink-sdk-java 依赖可用且文档完善后，取消下面代码的注释：
 *
 * <pre>{@code
 * // import com.openilink.sdk.OpenILinkClient;
 * // import com.openilink.sdk.config.ClientConfig;
 * // import com.openilink.sdk.listener.MessageListener;
 *
 * @Bean public OpenILinkClient openILinkClient() {
 *     ClientConfig config = ClientConfig.builder()
 *             .baseUrl(properties.getBaseUrl())
 *             .botToken(properties.getBotToken())
 *             .longPollingTimeoutMs(properties.getLongPollingTimeoutMs())
 *             .build();
 *     return new OpenILinkClient(config);
 * }
 * }</pre>
 * <p>
 * 具体 SDK API 请参考 GitHub 仓库中的示例代码：
 * <a href="https://github.com/openilink/openilink-sdk-java/tree/main/examples">openilink-sdk-java examples</a>
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class OpenILinkConfig {

    private final OpenILinkProperties properties;

    /**
     * SDK 客户端 Bean（当 SDK 可用时启用）
     * <p>
     * 当前使用 IlinkHttpClient 直接调用 iLink HTTP 协议，
     * 待 SDK 完善后可切换为 SDK 高级 API。
     */
    // @Bean
    // public OpenILinkClient openILinkClient() {
    //     log.info("初始化 OpenILinkClient...");
    //     ClientConfig config = ClientConfig.builder()
    //             .baseUrl(properties.getBaseUrl())
    //             .botToken(properties.getBotToken())
    //             .ilinkBotId(properties.getIlinkBotId())
    //             .longPollingTimeoutMs(properties.getLongPollingTimeoutMs())
    //             .maxRetries(properties.getMaxFailureCount())
    //             .retryIntervalMs(properties.getRetryIntervalSeconds() * 1000L)
    //             .build();
    //     return new OpenILinkClient(config);
    // }

    // @Bean
    // public MessageListener autoReplyMessageListener() {
    //     return event -> {
    //         System.out.println("📩 收到消息: " + event.getFromUserId() + " → " + event.getTextContent());
    //         // 自动回复
    //         event.reply("你好！我已收到你的消息。");
    //     };
    // }
}
