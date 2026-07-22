package com.example.wechatbot.tool;

import com.example.wechatbot.config.WeatherProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * 天气查询工具 —— 通过 Function Calling 查询城市天气
 * <p>
 * 使用 WeatherAPI (weatherapi.com) 或其他兼容接口，
 * 支持通过城市名称查询实时天气。
 */
@Slf4j
@Service
public class WeatherService implements ToolExecutor {

    private final WeatherProperties weatherProperties;
    private final ToolRegistry toolRegistry;
    private final ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public WeatherService(WeatherProperties weatherProperties,
                          ToolRegistry toolRegistry,
                          ObjectMapper objectMapper) {
        this.weatherProperties = weatherProperties;
        this.toolRegistry = toolRegistry;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void register() {
        toolRegistry.register(this);
    }

    @Override
    public ToolDefinition getDefinition() {
        try {
            ObjectNode properties = objectMapper.createObjectNode();
            ObjectNode cityProp = objectMapper.createObjectNode();
            cityProp.put("type", "string");
            cityProp.put("description", "城市名称，支持中文名（如'北京'、'上海'）或拼音（如'beijing'、'shanghai'）");
            properties.set("city", cityProp);

            ObjectNode params = objectMapper.createObjectNode();
            params.put("type", "object");
            params.set("properties", properties);

            ObjectNode required = objectMapper.createObjectNode();
            required.put("required", objectMapper.createArrayNode().add("city"));
            // 合并 required 到 params
            params.setAll((ObjectNode) required);

            return ToolDefinition.builder()
                    .name("get_weather")
                    .description("查询指定城市的实时天气信息，包括温度、天气状况、湿度、风速等")
                    .parameters(params)
                    .build();
        } catch (Exception e) {
            throw new RuntimeException("构建天气工具定义失败", e);
        }
    }

    @Override
    public String execute(Map<String, Object> arguments) {
        String city = (String) arguments.get("city");
        if (city == null || city.isBlank()) {
            return "{\"error\": \"请提供城市名称\"}";
        }

        try {
            return queryWeather(city.trim());
        } catch (Exception e) {
            log.error("天气查询失败: {} — {}", city, e.getMessage());
            return "{\"error\": \"天气查询失败: " + e.getMessage() + "\"}";
        }
    }

    /**
     * 调用天气 API 查询实时天气
     */
    private String queryWeather(String city) throws Exception {
        String encodedCity = URLEncoder.encode(city, StandardCharsets.UTF_8);
        String url = weatherProperties.getBaseUrl()
                + "/current.json?key=" + weatherProperties.getApiKey()
                + "&q=" + encodedCity + "&lang=zh";

        log.info("🌤️  查询天气: {} (API: {})", city,
                weatherProperties.getBaseUrl().replace(weatherProperties.getApiKey(), "***"));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(weatherProperties.getTimeoutSeconds()))
                .GET()
                .build();

        long start = System.currentTimeMillis();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        long elapsed = System.currentTimeMillis() - start;

        if (response.statusCode() == 200) {
            JsonNode json = objectMapper.readTree(response.body());

            // 检查是否有错误
            JsonNode errorNode = json.path("error");
            if (!errorNode.isMissingNode() && !errorNode.isNull()) {
                String errMsg = errorNode.path("message").asText("未知错误");
                log.warn("天气 API 返回错误: {}", errMsg);
                return "{\"error\": \"天气查询失败: " + errMsg + "\"}";
            }

            // 提取关键信息并格式化返回
            String formatted = formatWeatherResponse(json);
            log.info("✅ 天气查询成功 ({}ms): {}", elapsed, city);
            return formatted;

        } else {
            log.error("天气 API HTTP {} ({}ms): {}",
                    response.statusCode(), elapsed,
                    response.body().length() > 200
                            ? response.body().substring(0, 200) : response.body());
            return "{\"error\": \"天气 API 返回错误，状态码: " + response.statusCode() + "\"}";
        }
    }

    /**
     * 将天气 API 原始响应格式化为 LLM 友好的 JSON
     */
    private String formatWeatherResponse(JsonNode apiResponse) throws JsonProcessingException {
        JsonNode location = apiResponse.path("location");
        JsonNode current = apiResponse.path("current");

        ObjectNode result = objectMapper.createObjectNode();

        // 城市信息
        String cityName = location.path("name").asText("未知");
        String country = location.path("country").asText("");
        String region = location.path("region").asText("");
        result.put("city", cityName);
        result.put("country", country);
        result.put("region", region);

        // 天气信息
        result.put("temperature_c", current.path("temp_c").asDouble(0));
        result.put("temperature_f", current.path("temp_f").asDouble(0));
        result.put("condition", current.path("condition").path("text").asText("未知"));
        result.put("wind_kph", current.path("wind_kph").asDouble(0));
        result.put("wind_dir", current.path("wind_dir").asText(""));
        result.put("humidity", current.path("humidity").asInt(0));
        result.put("feelslike_c", current.path("feelslike_c").asDouble(0));
        result.put("uv", current.path("uv").asDouble(0));
        result.put("visibility_km", current.path("vis_km").asDouble(0));
        result.put("last_updated", current.path("last_updated").asText(""));

        return objectMapper.writeValueAsString(result);
    }
}
