package com.example.wechatbot.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 天气 API 配置属性
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "weather")
public class WeatherProperties {

    /** 天气 API 密钥 */
    private String apiKey = "";

    /** 天气 API 基础地址 */
    private String baseUrl = "https://api.weatherapi.com/v1";

    /** 请求超时时间（秒） */
    private int timeoutSeconds = 10;
}
