package com.example.wechatbot.service;

import com.example.wechatbot.config.LlmProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

/**
 * 语音服务 —— 语音识别 (ASR) + 语音合成 (TTS)
 * <p>
 * 基于 SiliconFlow / OpenAI 兼容音频 API：
 * - ASR: POST /v1/audio/transcriptions  (multipart/form-data)
 * - TTS: POST /v1/audio/speech           (JSON)
 * <p>
 * 支持的音频格式：mp3, wav, flac, ogg, m4a, opus 等。
 * 微信语音通常为 SILK/AMR 格式，需要先转码为常见格式。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SpeechService {

    private static final int MAX_RETRIES = 2;

    private final LlmProperties llmProperties;
    private final ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    // ==================== 语音识别 (ASR) ====================

    /**
     * 将音频文件转为文字
     *
     * @param audioBytes 音频文件字节数组
     * @param format     音频格式（如 "mp3", "wav", "ogg" 等，不带点）
     * @return 识别出的文字，失败返回 null
     */
    public String transcribe(byte[] audioBytes, String format) {
        if (!llmProperties.isAsrEnabled()) {
            log.info("ASR 未启用");
            return null;
        }
        if (audioBytes == null || audioBytes.length == 0) {
            log.warn("音频数据为空，跳过识别");
            return null;
        }

        String lastError = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                if (attempt > 0) {
                    long backoffMs = (long) Math.pow(2, attempt) * 1000;
                    log.info("ASR 重试第 {} 次 (等待 {}s)...", attempt, backoffMs / 1000);
                    Thread.sleep(backoffMs);
                }
                return doTranscribe(audioBytes, format);
            } catch (IOException e) {
                lastError = "IO错误: " + e.getMessage();
                log.warn("ASR IO异常 (attempt {}/{}): {}", attempt + 1, MAX_RETRIES + 1, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
                log.warn("ASR 异常 (attempt {}/{}): {}", attempt + 1, MAX_RETRIES + 1, e.getMessage());
            }
        }

        log.error("❌ ASR 全部 {} 次尝试失败: {}", MAX_RETRIES + 1, lastError);
        return null;
    }

    /**
     * 执行一次 ASR 调用
     */
    private String doTranscribe(byte[] audioBytes, String format) throws Exception {
        String url = llmProperties.getBaseUrl() + "/audio/transcriptions";

        // 构建 multipart/form-data 请求体
        String boundary = "----SpeechService" + UUID.randomUUID();
        byte[] body = buildMultipartBody(boundary, audioBytes, format);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(llmProperties.getTimeoutSeconds()))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Authorization", "Bearer " + llmProperties.getApiKey())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();

        long start = System.currentTimeMillis();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        long elapsed = System.currentTimeMillis() - start;

        if (response.statusCode() == 200) {
            JsonNode json = objectMapper.readTree(response.body());
            String text = json.path("text").asText("");
            if (!text.isBlank()) {
                log.info("✅ ASR 识别成功 ({}ms, {} 字节): {}", elapsed, audioBytes.length,
                        text.length() > 100 ? text.substring(0, 100) + "..." : text);
                return text.trim();
            }
            log.warn("ASR 返回空文本 ({}ms)", elapsed);
            return null;
        }

        log.error("❌ ASR HTTP {} ({}ms): {}",
                response.statusCode(), elapsed,
                response.body().length() > 300
                        ? response.body().substring(0, 300) + "..." : response.body());
        return null;
    }

    /**
     * 构建 multipart/form-data 请求体
     */
    private byte[] buildMultipartBody(String boundary, byte[] audioBytes, String format) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();

        String filename = "audio." + (format != null && !format.isBlank() ? format : "mp3");
        String mimeType = getMimeType(format);

        // --- model 字段 ---
        writePart(bos, boundary, "model", llmProperties.getAsrModel());

        // --- file 字段 ---
        writeFilePart(bos, boundary, "file", filename, mimeType, audioBytes);

        // --- language 字段（可选，让模型自动检测） ---
        writePart(bos, boundary, "language", "zh");

        // 结束边界
        bos.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return bos.toByteArray();
    }

    private void writePart(ByteArrayOutputStream bos, String boundary, String name, String value) throws IOException {
        bos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write("\r\n".getBytes(StandardCharsets.UTF_8));
        bos.write(value.getBytes(StandardCharsets.UTF_8));
        bos.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private void writeFilePart(ByteArrayOutputStream bos, String boundary, String name,
                                String filename, String mimeType, byte[] data) throws IOException {
        bos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write(("Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        bos.write(("Content-Type: " + mimeType + "\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write("\r\n".getBytes(StandardCharsets.UTF_8));
        bos.write(data);
        bos.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private String getMimeType(String format) {
        if (format == null) return "audio/mpeg";
        return switch (format.toLowerCase()) {
            case "mp3", "mpeg" -> "audio/mpeg";
            case "wav", "wave" -> "audio/wav";
            case "ogg", "opus" -> "audio/ogg";
            case "flac" -> "audio/flac";
            case "m4a" -> "audio/mp4";
            case "aac" -> "audio/aac";
            case "amr" -> "audio/amr";
            case "silk" -> "audio/silk";
            default -> "audio/" + format;
        };
    }

    // ==================== 语音合成 (TTS) ====================

    /**
     * 将文字转为语音
     *
     * @param text 要合成的文字
     * @return 音频字节数组（通常为 MP3 格式），失败返回 null
     */
    public byte[] synthesize(String text) {
        if (!llmProperties.isTtsEnabled()) {
            log.info("TTS 未启用");
            return null;
        }
        if (text == null || text.isBlank()) {
            log.warn("TTS 文本为空");
            return null;
        }

        // 限制文本长度（TTS 通常有长度限制）
        String input = text.length() > 500 ? text.substring(0, 500) : text;

        String lastError = null;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                if (attempt > 0) {
                    long backoffMs = (long) Math.pow(2, attempt) * 1000;
                    log.info("TTS 重试第 {} 次 (等待 {}s)...", attempt, backoffMs / 1000);
                    Thread.sleep(backoffMs);
                }
                return doSynthesize(input);
            } catch (IOException e) {
                lastError = "IO错误: " + e.getMessage();
                log.warn("TTS IO异常 (attempt {}/{}): {}", attempt + 1, MAX_RETRIES + 1, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
                log.warn("TTS 异常 (attempt {}/{}): {}", attempt + 1, MAX_RETRIES + 1, e.getMessage());
            }
        }

        log.error("❌ TTS 全部 {} 次尝试失败: {}", MAX_RETRIES + 1, lastError);
        return null;
    }

    /**
     * 执行一次 TTS 调用
     */
    private byte[] doSynthesize(String text) throws Exception {
        String url = llmProperties.getBaseUrl() + "/audio/speech";

        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", llmProperties.getTtsModel());
        body.put("input", text);
        body.put("voice", llmProperties.getTtsVoice());
        body.put("speed", llmProperties.getTtsSpeed());
        body.put("response_format", "mp3");

        String bodyJson = objectMapper.writeValueAsString(body);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(llmProperties.getTimeoutSeconds()))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + llmProperties.getApiKey())
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson))
                .build();

        long start = System.currentTimeMillis();
        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        long elapsed = System.currentTimeMillis() - start;

        if (response.statusCode() == 200) {
            byte[] audio = response.body();
            if (audio != null && audio.length > 0) {
                log.info("✅ TTS 合成成功 ({}ms, {} 字节): {}",
                        elapsed, audio.length,
                        text.length() > 50 ? text.substring(0, 50) + "..." : text);
                return audio;
            }
            log.warn("TTS 返回空音频 ({}ms)", elapsed);
            return null;
        }

        // TTS 响应是二进制，错误时尝试解析为文本
        String errorBody = response.body() != null
                ? new String(response.body(), StandardCharsets.UTF_8)
                : "(empty)";
        log.error("❌ TTS HTTP {} ({}ms): {}",
                response.statusCode(), elapsed,
                errorBody.length() > 300 ? errorBody.substring(0, 300) + "..." : errorBody);
        return null;
    }

    /**
     * 测试 ASR 连通性
     */
    public java.util.Map<String, Object> asrHealthCheck() {
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("enabled", llmProperties.isAsrEnabled());
        result.put("model", llmProperties.getAsrModel());
        result.put("apiBase", llmProperties.getBaseUrl());
        if (!llmProperties.isAsrEnabled()) {
            result.put("status", "DISABLED");
            return result;
        }
        result.put("status", "OK (需要实际音频文件测试)");
        return result;
    }

    /**
     * 测试 TTS 连通性
     */
    public java.util.Map<String, Object> ttsHealthCheck() {
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("enabled", llmProperties.isTtsEnabled());
        result.put("model", llmProperties.getTtsModel());
        result.put("voice", llmProperties.getTtsVoice());
        result.put("speed", llmProperties.getTtsSpeed());
        result.put("apiBase", llmProperties.getBaseUrl());
        if (!llmProperties.isTtsEnabled()) {
            result.put("status", "DISABLED");
            return result;
        }
        result.put("status", "OK (需要实际文本测试)");
        return result;
    }

    // ==================== 音频工具方法 ====================

    /**
     * 估算 MP3 音频时长（毫秒）
     * <p>
     * 通过解析第一个有效 MPEG 音频帧头来获取比特率和采样率，
     * 再根据文件总大小计算时长。比简单的"字节数÷比特率"估算更准确。
     * <p>
     * 如果无法解析帧头（非标准 MP3），则回退到粗略估算 (128kbps)。
     *
     * @param mp3Data MP3 音频字节数组
     * @return 估算的时长（毫秒），最少返回 500ms
     */
    public int estimateMp3Duration(byte[] mp3Data) {
        if (mp3Data == null || mp3Data.length < 4) {
            return 500;
        }

        // 扫描前 8KB 寻找第一个有效 MPEG 帧同步头
        int scanEnd = Math.min(mp3Data.length - 4, 8192);
        for (int i = 0; i < scanEnd; i++) {
            // MPEG 帧同步: 0xFFE0 (11 个连续的 1 位)
            if ((mp3Data[i] & 0xFF) == 0xFF && (mp3Data[i + 1] & 0xE0) == 0xE0) {
                int header = ((mp3Data[i] & 0xFF) << 24)
                           | ((mp3Data[i + 1] & 0xFF) << 16)
                           | ((mp3Data[i + 2] & 0xFF) << 8)
                           | (mp3Data[i + 3] & 0xFF);

                // 检查 layer 字段不能是 00 (reserved)
                int layerBits = (header >> 17) & 0x03;
                if (layerBits == 0) continue;

                // 检查 bitrate 字段不能是 1111 (bad) 或 0000 (free)
                int bitrateBits = (header >> 12) & 0x0F;
                if (bitrateBits == 0 || bitrateBits == 0x0F) continue;

                // 检查 sample rate 字段不能是 11 (reserved)
                int sampleRateBits = (header >> 10) & 0x03;
                if (sampleRateBits == 3) continue;

                int mpegVersion = (header >> 19) & 0x03;
                int layer = 4 - layerBits; // 1=Layer3, 2=Layer2, 3=Layer1

                int bitrate = getMpegBitrate(mpegVersion, layer, bitrateBits);
                int sampleRate = getMpegSampleRate(mpegVersion, sampleRateBits);
                int samplesPerFrame = getMpegSamplesPerFrame(mpegVersion, layer);
                int padding = (header >> 9) & 0x01;

                if (bitrate <= 0 || sampleRate <= 0) continue;

                // 计算帧大小: Layer 1: (12 * bitrate / samplerate + padding) * 4
                //             Layer 2/3: 144 * bitrate / samplerate + padding
                int frameSize;
                if (layer == 3) { // Layer 1
                    frameSize = (12 * bitrate * 1000 / sampleRate + padding) * 4;
                } else {
                    frameSize = 144 * bitrate * 1000 / sampleRate + padding;
                }

                if (frameSize <= 0) continue;

                // 估算总帧数
                int totalFrames = mp3Data.length / frameSize;
                double durationMs = (double) totalFrames * samplesPerFrame / sampleRate * 1000.0;

                int result = (int) Math.max(durationMs, 500);
                log.debug("MP3 时长估算: {}ms ({}kbps, {}Hz, {}帧, {}字节)",
                        result, bitrate, sampleRate, totalFrames, mp3Data.length);
                return result;
            }
        }

        // 回退：假设 128kbps MP3 (~16KB/s)
        int fallbackMs = Math.max((mp3Data.length / 16), 1) * 1000;
        log.debug("MP3 时长估算(回退:128kbps): {}ms ({}字节)", fallbackMs, mp3Data.length);
        return fallbackMs;
    }

    /**
     * MPEG 比特率表 (kbps)
     * 索引: [MPEG版本][Layer] → 查表
     * MPEG版本: 0=2.5, 1=reserved, 2=2, 3=1
     * Layer: 1=Layer3, 2=Layer2, 3=Layer1
     */
    private int getMpegBitrate(int mpegVersion, int layer, int index) {
        // MPEG 1, Layer 1
        int[][] table = {
            // MPEG 2.5 (version=0)
            {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}, // Layer reserved
            {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0}, // Layer3
            {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0}, // Layer2
            {0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256, 0}, // Layer1
        };

        // MPEG 2 (version=2), same bitrates as MPEG 2.5
        // MPEG 1 (version=3)
        int[][] mpeg1Table = {
            {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0},
            {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0}, // Layer3
            {0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 0}, // Layer2
            {0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448, 0}, // Layer1
        };

        if (index < 0 || index >= 16) return 0;
        if (mpegVersion == 3) { // MPEG 1
            if (layer >= 1 && layer <= 3) return mpeg1Table[layer][index];
        } else { // MPEG 2 or 2.5
            if (layer >= 1 && layer <= 3) return table[layer][index];
        }
        return 0;
    }

    private int getMpegSampleRate(int mpegVersion, int index) {
        return switch (mpegVersion) {
            case 0 -> switch (index) { // MPEG 2.5
                case 0 -> 11025;
                case 1 -> 12000;
                case 2 -> 8000;
                default -> 0;
            };
            case 2 -> switch (index) { // MPEG 2
                case 0 -> 22050;
                case 1 -> 24000;
                case 2 -> 16000;
                default -> 0;
            };
            case 3 -> switch (index) { // MPEG 1
                case 0 -> 44100;
                case 1 -> 48000;
                case 2 -> 32000;
                default -> 0;
            };
            default -> 0;
        };
    }

    private int getMpegSamplesPerFrame(int mpegVersion, int layer) {
        if (layer == 3) return 384; // Layer 1
        if (layer == 2) return 1152; // Layer 2
        // Layer 3 (MP3)
        return (mpegVersion == 3) ? 1152 : 576; // MPEG 1: 1152, MPEG 2/2.5: 576
    }
}
