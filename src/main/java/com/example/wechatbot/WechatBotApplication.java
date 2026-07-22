package com.example.wechatbot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * 微信 ClawBot Spring Boot 启动类
 * <p>
 * 基于 OpenILink SDK (iLink 协议) 接入微信个人号 Bot，
 * 实现控制台消息监听 + 固定内容自动回复。
 *
 * @see <a href="https://github.com/openilink/openilink-sdk-java">openilink-sdk-java</a>
 */
@EnableAsync
@SpringBootApplication
public class WechatBotApplication {

    public static void main(String[] args) {
        SpringApplication.run(WechatBotApplication.class, args);
    }
}
