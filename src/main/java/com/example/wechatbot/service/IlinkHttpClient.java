package com.example.wechatbot.service;

import com.example.wechatbot.config.OpenILinkProperties;
import com.example.wechatbot.model.MessageEvent;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * iLink 协议 HTTP 客户端（备选方案）
 * <p>
 * 当 OpenILink SDK 不可用或需要更精细的控制时，
 * 直接调用 iLink Bot 的 5 个核心 HTTP 接口。
 * <p>
 * 接口：
 * 1. getUpdates  — 长轮询接收新消息
 * 2. sendMessage — 发送消息
 * 3. getUploadUrl — 获取文件上传地址
 * 4. getConfig   — 获取 Bot 配置
 * 5. sendTyping  — 发送"正在输入…"状态
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IlinkHttpClient {

    private final OpenILinkProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /**
     * 长轮询获取新消息
     *
     * @param cursor  消息游标（首次为空）
     * @param timeoutMs 超时时间（毫秒）
     * @return 响应 JSON 节点
     */
    public JsonNode getUpdates(String cursor, int timeoutMs) throws Exception {
        String url = properties.getBaseUrl() + "/ilink/bot/getupdates";

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("getupdatesbuf", cursor != null ? cursor : "");
        body.put("longpollingtimeoutms", timeoutMs);
        body.put("getupdatesbufversion", 2);

        HttpRequest request = buildRequest(url, body);
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        log.debug("getUpdates response status: {}, cursor: {}", response.statusCode(), cursor);

        if (response.statusCode() == 200) {
            return objectMapper.readTree(response.body());
        }
        // 超时是正常情况，返回空
        return null;
    }

    /**
     * 发送文本消息
     *
     * @param toUserId      接收方用户 ID
     * @param contextToken  上下文 Token（从收到的消息中提取）
     * @param text          消息文本内容
     * @return 是否发送成功
     */
    public boolean sendMessage(String toUserId, String contextToken, String text) throws Exception {
        String url = properties.getBaseUrl() + "/ilink/bot/sendmessage";

        Map<String, Object> textItem = new LinkedHashMap<>();
        textItem.put("text", text);

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", 1); // TYPE_TEXT
        item.put("text_item", textItem);

        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("from_user_id", "");
        msg.put("to_user_id", toUserId);
        msg.put("client_id", generateClientId());
        msg.put("message_type", 2);
        msg.put("message_state", 2);
        msg.put("context_token", contextToken);
        msg.put("item_list", List.of(item));

        Map<String, Object> baseInfo = new LinkedHashMap<>();
        baseInfo.put("channel_version", "2.5.3");
        baseInfo.put("bot_agent", "openilink-java/1.0.0");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("msg", msg);
        body.put("base_info", baseInfo);

        HttpRequest request = buildRequest(url, body);
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        log.info("sendMessage response: status={}, body={}", response.statusCode(),
                response.body().length() > 500
                        ? response.body().substring(0, 500) + "..." : response.body());

        if (response.statusCode() == 200) {
            JsonNode json = objectMapper.readTree(response.body());
            int ret = json.path("ret").asInt(-1);
            if (ret == 0) {
                log.info("✅ sendMessage 成功 → {}", toUserId);
                return true;
            }
            // errcode = -14 表示会话过期，需暂停
            if (ret == -14) {
                log.warn("会话已过期 (errcode=-14)，需暂停 {} 分钟", properties.getPauseOnSessionExpiredMinutes());
            }
            log.info("sendMessage 被拒: ret={}, errmsg={}", ret, json.path("errmsg").asText(""));
        } else {
            log.info("sendMessage HTTP {}", response.statusCode());
        }
        return false;
    }

    /**
     * 发送文本消息（宽松模式：HTTP 200 就算成功）
     * <p>
     * iLink 的 sendmessage 可能 ret != 0 但消息仍然送达。
     * 此方法 HTTP 200 即返回 true，不检查 ret 码。
     */
    public boolean sendMessageAndCount(String toUserId, String contextToken, String text) throws Exception {
        String url = properties.getBaseUrl() + "/ilink/bot/sendmessage";

        Map<String, Object> textItem = new LinkedHashMap<>();
        textItem.put("text", text);

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", 1);
        item.put("text_item", textItem);

        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("from_user_id", "");
        msg.put("to_user_id", toUserId);
        msg.put("client_id", generateClientId());
        msg.put("message_type", 2);
        msg.put("message_state", 2);
        msg.put("context_token", contextToken);
        msg.put("item_list", List.of(item));

        Map<String, Object> baseInfo = new LinkedHashMap<>();
        baseInfo.put("channel_version", "2.5.3");
        baseInfo.put("bot_agent", "openilink-java/1.0.0");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("msg", msg);
        body.put("base_info", baseInfo);

        HttpRequest request = buildRequest(url, body);
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        log.info("sendMessageAndCount: HTTP {} body={}", response.statusCode(),
                response.body().length() > 300
                        ? response.body().substring(0, 300) + "..." : response.body());

        // HTTP 200 即视为发送成功（消息可能已送达，即使 ret != 0）
        return response.statusCode() == 200;
    }

    /**
     * 发送"正在输入…"状态
     * <p>
     * 在微信聊天顶部显示"对方正在输入..."，持续约 5-8 秒。
     * 如果 LLM 处理时间较长，需要在处理期间定期刷新。
     *
     * @param toUserId     接收方用户 ID
     * @param contextToken 上下文 Token
     * @return 是否发送成功
     */
    public boolean sendTyping(String toUserId, String contextToken) throws Exception {
        String url = properties.getBaseUrl() + "/ilink/bot/sendtyping";

        // iLink sendTyping 请求体（尝试常见格式）
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("to_user_id", toUserId);
        body.put("context_token", contextToken);
        body.put("client_id", generateClientId());

        Map<String, Object> baseInfo = new LinkedHashMap<>();
        baseInfo.put("channel_version", "2.5.3");
        baseInfo.put("bot_agent", "openilink-java/1.0.0");
        body.put("base_info", baseInfo);

        HttpRequest request = buildRequest(url, body);
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        boolean ok = response.statusCode() == 200;
        if (ok) {
            try {
                JsonNode json = objectMapper.readTree(response.body());
                int ret = json.path("ret").asInt(-1);
                ok = (ret == 0);
            } catch (Exception ignored) {
                // 响应体可能为空，200 即可
            }
        }

        log.debug("sendTyping to: {}, status: {}, ok: {}", toUserId, response.statusCode(), ok);
        return ok;
    }

    /**
     * 获取上传 URL（用于发送图片/文件等媒体消息）
     */
    public JsonNode getUploadUrl() throws Exception {
        // 无参数版本 — 尝试多种请求体格式
        return getUploadUrl("audio", "voice.mp3", 0);
    }

    /**
     * 获取上传 URL（带文件元数据）
     *
     * @param fileType 文件类型 (audio, image, video, file)
     * @param fileName 文件名
     * @param fileSize 文件大小（字节）
     */
    public JsonNode getUploadUrl(String fileType, String fileName, int fileSize) throws Exception {
        String url = properties.getBaseUrl() + "/ilink/bot/getuploadurl";

        // 尝试多种请求体格式（iLink API 无公开文档，需覆盖各种可能的字段名）
        String[][][] bodyFormats = {
            // 格式1: 标准字段名
            {{"file_type", fileType}, {"file_name", fileName}, {"file_size", String.valueOf(fileSize)}},
            // 格式2: type + name + size
            {{"type", fileType}, {"name", fileName}, {"size", String.valueOf(fileSize)}},
            // 格式3: media_type
            {{"media_type", fileType}, {"filename", fileName}},
            // 格式4: 空 body（兜底）
            {},
        };

        for (String[][] fields : bodyFormats) {
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                for (String[] field : fields) {
                    if (field.length >= 2) {
                        body.put(field[0], field[1]);
                    }
                }

                String bodyJson = objectMapper.writeValueAsString(body);
                log.debug("getUploadUrl 尝试: {}", bodyJson);

                HttpRequest request = buildRequest(url, body);
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() == 200) {
                    JsonNode json = objectMapper.readTree(response.body());
                    // 检查是否有有效响应（有 upload_url 或 url 字段）
                    String uploadUrl = json.path("upload_url").asText("");
                    if (uploadUrl.isEmpty()) uploadUrl = json.path("url").asText("");
                    if (uploadUrl.isEmpty()) uploadUrl = json.path("uploadUrl").asText("");

                    if (!uploadUrl.isEmpty() || json.path("ret").asInt(-1) == 0) {
                        log.info("✅ getUploadUrl 成功 (格式: {}字段): upload_url={}",
                                fields.length,
                                !uploadUrl.isEmpty() ? uploadUrl.substring(0, 60) + "..." : "(另见file_id)");
                        return json;
                    }
                    log.debug("getUploadUrl 返回 200 但无有效字段, 响应: {}",
                            response.body().length() > 300
                                    ? response.body().substring(0, 300) + "..." : response.body());
                } else {
                    log.debug("getUploadUrl HTTP {} (格式: {}字段): {}",
                            response.statusCode(), fields.length,
                            response.body().length() > 200
                                    ? response.body().substring(0, 200) : response.body());
                }
            } catch (Exception e) {
                log.debug("getUploadUrl 格式尝试异常: {}", e.getMessage());
            }
        }

        log.error("❌ getUploadUrl 所有格式均失败");
        return null;
    }

    /**
     * 获取 Bot 配置
     */
    public JsonNode getConfig() throws Exception {
        String url = properties.getBaseUrl() + "/ilink/bot/getconfig";
        HttpRequest request = buildRequest(url, Map.of());
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 200) {
            return objectMapper.readTree(response.body());
        }
        return null;
    }

    /**
     * 构建带认证头的 HTTP 请求
     */
    private HttpRequest buildRequest(String url, Map<String, Object> body) throws Exception {
        String bodyJson = objectMapper.writeValueAsString(body);

        return HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(properties.getLongPollingTimeoutMs() + 5000))
                .header("Content-Type", "application/json")
                .header("AuthorizationType", "ilink_bot_token")
                .header("Authorization", "Bearer " + properties.getBotToken())
                .header("X-WECHAT-UIN", Base64.getEncoder()
                        .encodeToString(String.valueOf(new Random().nextInt()).getBytes()))
                .header("iLink-App-Id", "bot")
                .header("iLink-App-ClientVersion", "2.5.3")
                // Content-Length 由 Java HttpClient 自动设置，手动设会报错
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson))
                .build();
    }

    /**
     * 下载文件（用于获取语音消息的音频文件等）
     *
     * @param fileUrl 文件下载地址
     * @return 文件字节数组，失败返回 null
     */
    public byte[] downloadFile(String fileUrl) throws Exception {
        log.debug("下载文件: {}", fileUrl);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(fileUrl))
                .timeout(Duration.ofSeconds(60))
                .header("AuthorizationType", "ilink_bot_token")
                .header("Authorization", "Bearer " + properties.getBotToken())
                .GET()
                .build();

        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());

        if (response.statusCode() == 200) {
            byte[] data = response.body();
            log.info("✅ 文件下载成功: {} 字节, url={}", data != null ? data.length : 0, fileUrl);
            return data;
        }

        log.warn("文件下载失败: HTTP {}, url={}", response.statusCode(), fileUrl);
        return null;
    }

    /**
     * 发送语音消息
     * <p>
     * 策略（按优先级）：
     * 1. 上传文件获取 file_id → 发送语音消息（标准流程）
     * 2. base64 内联音频数据（跳过上传步骤）
     * 3. 作为文件消息发送（type=5, 兜底方案）
     * <p>
     * 全部失败则返回 false，由调用方回退到文字回复。
     *
     * @param toUserId      接收方用户 ID
     * @param contextToken  上下文 Token
     * @param audioData     音频文件字节数组
     * @param format        音频格式 (mp3, wav, amr, silk 等)
     * @param durationMs    语音时长（毫秒）
     * @return 是否发送成功
     */
    public boolean sendVoiceMessage(String toUserId, String contextToken,
                                     byte[] audioData, String format, int durationMs) throws Exception {
        log.info("📤 开始发送语音消息: to={}, format={}, size={}bytes, duration={}ms",
                toUserId, format, audioData.length, durationMs);

        // ================================================================
        // 准备多种格式的音频数据（原始 MP3 + SILK 转换版）
        // ================================================================
        byte[] silkData = null;
        if (!"silk".equalsIgnoreCase(format) && !"amr".equalsIgnoreCase(format)) {
            silkData = convertAudioToSilk(audioData, format);
            if (silkData != null) {
                log.info("MP3→SILK 转换成功: {} → {} 字节", audioData.length, silkData.length);
            }
        } else {
            silkData = audioData; // 已经是 SILK/AMR
        }

        // ================================================================
        // 策略 1：上传文件 → 获取 file_id → 发送语音消息
        // ================================================================
        // 优先尝试 SILK 格式（微信原生格式，兼容性最好）
        byte[][] uploadCandidates = silkData != null
                ? new byte[][]{silkData, audioData}
                : new byte[][]{audioData};
        String[] uploadFormats = silkData != null
                ? new String[]{"silk", format}
                : new String[]{format};

        for (int i = 0; i < uploadCandidates.length; i++) {
            byte[] data = uploadCandidates[i];
            String fmt = uploadFormats[i];
            try {
                long uploadStart = System.currentTimeMillis();
                String fileId = uploadFile(data, fmt);
                long uploadElapsed = System.currentTimeMillis() - uploadStart;

                if (fileId != null && !fileId.isEmpty()) {
                    log.info("📤 音频上传完成: fileId={}, format={} ({}ms)", fileId, fmt, uploadElapsed);

                    // 确定 encode_type (iLink 编码类型: 0=pcm, 1=amr, 2=mp3, 4=silk)
                    int encodeType = getEncodeTypeForFormat(fmt);

                    // 尝试多种 voice_item 格式
                    if (tryVoiceItemWithFileId(toUserId, contextToken, fileId, durationMs, fmt, encodeType)) {
                        return true;
                    }
                }
            } catch (Exception e) {
                log.warn("策略1 上传失败 (format={}): {}", fmt, e.getMessage());
            }
        }

        // ================================================================
        // 策略 2：base64 内联音频数据（跳过上传步骤）
        // ================================================================
        log.info("尝试策略2: base64 内联音频...");
        byte[][] inlineCandidates = silkData != null
                ? new byte[][]{silkData, audioData}
                : new byte[][]{audioData};
        String[] inlineFormats = silkData != null
                ? new String[]{"silk", format}
                : new String[]{format};

        for (int i = 0; i < inlineCandidates.length; i++) {
            byte[] data = inlineCandidates[i];
            String fmt = inlineFormats[i];
            int encodeType = getEncodeTypeForFormat(fmt);

            if (tryVoiceItemBase64Inline(toUserId, contextToken, data, fmt, durationMs, encodeType)) {
                log.info("✅ 策略2 (base64) 发送成功");
                return true;
            }
        }

        // ================================================================
        // 策略 3：作为文件消息发送（type=5, 兜底方案）
        // ================================================================
        log.info("尝试策略3: 作为文件消息发送...");
        try {
            if (trySendAsFileMessage(toUserId, contextToken, audioData, format)) {
                log.info("✅ 策略3 (文件消息) 发送成功");
                return true;
            }
        } catch (Exception e) {
            log.warn("策略3 (文件消息) 异常: {}", e.getMessage());
        }

        // ================================================================
        // 全部策略失败
        // ================================================================
        log.error("❌ 所有语音发送策略均失败 ({} 字节, {}ms)", audioData.length, durationMs);
        return false;
    }

    /**
     * 尝试发送一条语音消息（使用给定的 voice_item 结构）
     *
     * @return true 如果 iLink 返回 ret=0
     */
    private boolean trySendVoiceItem(String toUserId, String contextToken,
                                     Map<String, Object> voiceItem) throws Exception {
        String url = properties.getBaseUrl() + "/ilink/bot/sendmessage";

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", 3); // TYPE_VOICE
        item.put("voice_item", voiceItem);

        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("from_user_id", "");
        msg.put("to_user_id", toUserId);
        msg.put("client_id", generateClientId());
        msg.put("message_type", 2);
        msg.put("message_state", 2);
        msg.put("context_token", contextToken);
        msg.put("item_list", List.of(item));

        Map<String, Object> baseInfo = new LinkedHashMap<>();
        baseInfo.put("channel_version", "2.5.3");
        baseInfo.put("bot_agent", "openilink-java/1.0.0");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("msg", msg);
        body.put("base_info", baseInfo);

        String bodyJson = objectMapper.writeValueAsString(body);

        // DEBUG 级别打印完整请求体（截断 base64 数据方便阅读）
        String debugBody = bodyJson.length() > 800
                ? bodyJson.substring(0, 800) + "...(truncated, total=" + bodyJson.length() + ")"
                : bodyJson;
        log.debug("trySendVoiceItem request: {}", debugBody);

        HttpRequest request = buildRequest(url, body);
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        int statusCode = response.statusCode();
        String responseBody = response.body();

        log.debug("trySendVoiceItem response: HTTP {} body={}",
                statusCode,
                responseBody.length() > 500
                        ? responseBody.substring(0, 500) + "..." : responseBody);

        if (statusCode == 200) {
            JsonNode json = objectMapper.readTree(responseBody);
            int ret = json.path("ret").asInt(-1);
            if (ret == 0) {
                log.info("✅ 语音消息发送成功: voice_item keys={}, ret=0", voiceItem.keySet());
                return true;
            }
            String errmsg = json.path("errmsg").asText("");
            int errcode = json.path("errcode").asInt(0);
            log.info("语音消息被拒: ret={}, errcode={}, errmsg={}, voice_item keys={}",
                    ret, errcode, !errmsg.isEmpty() ? errmsg : "(无)", voiceItem.keySet());
        } else {
            log.info("语音消息 HTTP {}: {}", statusCode,
                    responseBody.length() > 300 ? responseBody.substring(0, 300) : responseBody);
        }
        return false;
    }

    /**
     * 上传文件到 iLink（用于发送语音/图片/视频等媒体消息）
     * <p>
     * 流程：
     * 1. 调用 getUploadUrl 获取上传地址和凭证
     * 2. 将文件上传到该地址（先尝试 PUT，失败则尝试 multipart POST）
     * 3. 返回 file_id 用于后续消息发送
     *
     * @param fileData 文件字节数组
     * @param format   文件格式/扩展名
     * @return file_id，失败返回 null
     */
    public String uploadFile(byte[] fileData, String format) throws Exception {
        if (fileData == null || fileData.length == 0) {
            log.warn("文件数据为空，跳过上传");
            return null;
        }

        // 1. 获取上传 URL（带文件元数据）
        String fileName = "voice." + (format != null ? format : "mp3");
        log.debug("获取上传 URL (format={}, size={})...", format, fileData.length);
        JsonNode uploadInfo = getUploadUrl("audio", fileName, fileData.length);
        if (uploadInfo == null) {
            log.error("❌ 获取上传 URL 失败: getUploadUrl 返回 null");
            return null;
        }

        String uploadUrl = uploadInfo.path("upload_url").asText("");
        String fileId = uploadInfo.path("file_id").asText("");

        log.debug("getUploadUrl 响应: upload_url={}, file_id={}, 完整响应={}",
                !uploadUrl.isEmpty() ? uploadUrl : "(空)",
                !fileId.isEmpty() ? fileId : "(空)",
                uploadInfo.toString());

        if (uploadUrl.isEmpty()) {
            // 尝试其他可能的字段名
            String[] altFields = {"url", "uploadUrl", "UploadUrl", "upload_url", "link", "href"};
            for (String field : altFields) {
                uploadUrl = uploadInfo.path(field).asText("");
                if (!uploadUrl.isEmpty()) break;
            }
            if (uploadUrl.isEmpty()) {
                log.error("❌ 上传 URL 为空，getUploadUrl 响应中没有找到 upload_url 字段");
                log.error("   完整响应: {}", uploadInfo);
                return null;
            }
        }

        // 2. 上传文件 — 先尝试 PUT，失败则尝试 multipart POST
        String mimeType = getMimeTypeForFormat(format);
        String resultFileId = tryUploadPut(uploadUrl, fileData, mimeType, fileId);
        if (resultFileId != null) return resultFileId;

        log.info("PUT 上传失败，尝试 multipart/form-data POST...");
        resultFileId = tryUploadMultipart(uploadUrl, fileData, fileName, mimeType, fileId);
        if (resultFileId != null) return resultFileId;

        log.error("❌ 文件上传全部方式失败 (PUT + multipart)");
        return null;
    }

    /**
     * 使用 PUT 方式上传文件
     */
    private String tryUploadPut(String uploadUrl, byte[] fileData, String mimeType, String fileId) {
        try {
            log.info("📤 PUT 上传: {} 字节, Content-Type={}", fileData.length, mimeType);

            HttpRequest uploadRequest = HttpRequest.newBuilder()
                    .uri(URI.create(uploadUrl))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", mimeType)
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(fileData))
                    .build();

            long start = System.currentTimeMillis();
            HttpResponse<String> uploadResponse = httpClient.send(uploadRequest,
                    HttpResponse.BodyHandlers.ofString());
            long elapsed = System.currentTimeMillis() - start;

            if (uploadResponse.statusCode() == 200 || uploadResponse.statusCode() == 201) {
                return extractFileIdFromResponse(uploadResponse.body(), fileId, elapsed, fileData.length);
            }

            log.debug("PUT 上传 HTTP {} ({}ms): {}",
                    uploadResponse.statusCode(), elapsed,
                    uploadResponse.body().length() > 200
                            ? uploadResponse.body().substring(0, 200) : uploadResponse.body());
        } catch (Exception e) {
            log.debug("PUT 上传异常: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 使用 multipart/form-data POST 方式上传文件
     */
    private String tryUploadMultipart(String uploadUrl, byte[] fileData,
                                      String fileName, String mimeType, String fileId) {
        try {
            String boundary = "----IlkUpload" + UUID.randomUUID().toString().replace("-", "");
            byte[] multipartBody = buildFileMultipartBody(boundary, fileName, mimeType, fileData);

            log.info("📤 Multipart POST 上传: {} 字节, Content-Type=multipart/form-data", fileData.length);

            HttpRequest uploadRequest = HttpRequest.newBuilder()
                    .uri(URI.create(uploadUrl))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody))
                    .build();

            long start = System.currentTimeMillis();
            HttpResponse<String> uploadResponse = httpClient.send(uploadRequest,
                    HttpResponse.BodyHandlers.ofString());
            long elapsed = System.currentTimeMillis() - start;

            if (uploadResponse.statusCode() == 200 || uploadResponse.statusCode() == 201) {
                return extractFileIdFromResponse(uploadResponse.body(), fileId, elapsed, fileData.length);
            }

            log.debug("Multipart 上传 HTTP {} ({}ms): {}",
                    uploadResponse.statusCode(), elapsed,
                    uploadResponse.body().length() > 200
                            ? uploadResponse.body().substring(0, 200) : uploadResponse.body());
        } catch (Exception e) {
            log.debug("Multipart 上传异常: {}", e.getMessage());
        }
        return null;
    }

    /**
     * 从上传响应中提取 file_id
     */
    private String extractFileIdFromResponse(String responseBody, String presetFileId,
                                              long elapsedMs, int fileSize) {
        log.info("✅ 文件上传成功: {} 字节 ({}ms)", fileSize, elapsedMs);

        String fileId = presetFileId;
        if (fileId == null || fileId.isEmpty()) {
            try {
                JsonNode uploadResult = objectMapper.readTree(responseBody);
                String[] idFields = {"file_id", "fileid", "FileId", "id", "key", "object_key", "media_id"};
                for (String field : idFields) {
                    fileId = uploadResult.path(field).asText("");
                    if (!fileId.isEmpty()) {
                        log.info("  从上传响应解析到 fileId: {}={}", field, fileId);
                        break;
                    }
                }
            } catch (Exception ignored) {
                String body = responseBody;
                if (body != null && !body.isBlank() && body.length() < 200) {
                    fileId = body.trim();
                    log.info("  从上传响应文本解析到 fileId: {}", fileId);
                }
            }
        }
        return !fileId.isEmpty() ? fileId : "uploaded-" + System.currentTimeMillis();
    }

    /**
     * 构建文件上传的 multipart/form-data 请求体
     */
    private byte[] buildFileMultipartBody(String boundary, String fileName,
                                           String mimeType, byte[] fileData) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();

        // file 字段
        bos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        bos.write(("Content-Type: " + mimeType + "\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write("\r\n".getBytes(StandardCharsets.UTF_8));
        bos.write(fileData);
        bos.write("\r\n".getBytes(StandardCharsets.UTF_8));

        // 也尝试 media 字段名
        bos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write(("Content-Disposition: form-data; name=\"media\"; filename=\"" + fileName + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        bos.write(("Content-Type: " + mimeType + "\r\n").getBytes(StandardCharsets.UTF_8));
        bos.write("\r\n".getBytes(StandardCharsets.UTF_8));
        bos.write(fileData);
        bos.write("\r\n".getBytes(StandardCharsets.UTF_8));

        // 结束边界
        bos.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return bos.toByteArray();
    }

    // ================================================================
    // 语音发送辅助方法
    // ================================================================

    /**
     * 发送微信原生语音消息 (type=3) — base64 内联方式
     * <p>
     * 不依赖上传，直接将音频数据 base64 编码后内联在 voice_item 中发送。
     * 微信会显示为可点击播放的语音条。
     *
     * @param toUserId     接收方用户 ID
     * @param contextToken 上下文 Token
     * @param audioData    音频数据（SILK 格式兼容性最好，MP3 也可尝试）
     * @param format       音频格式 (silk/mp3/amr)
     * @param durationMs   语音时长（毫秒）
     * @return 是否发送成功
     */
    public boolean sendVoiceMessageInline(String toUserId, String contextToken,
                                           byte[] audioData, String format, int durationMs) throws Exception {
        log.info("🎤 发送内联语音消息: to={}, format={}, size={}bytes, duration={}ms",
                toUserId, format, audioData.length, durationMs);

        String base64Audio = Base64.getEncoder().encodeToString(audioData);
        int encodeType = getEncodeTypeForFormat(format);

        // 微信 voice_item 标准字段: voice_data(base64) + encode_type + playtime + sample_rate + bits_per_sample
        Object[][] inlineFormats = {
            // 格式1: 标准 iLink 语音字段
            {"voice_data", base64Audio, "encode_type", encodeType, "playtime", durationMs,
             "sample_rate", 24000, "bits_per_sample", 16},
            // 格式2: 带 format 字段
            {"voice_data", base64Audio, "encode_type", encodeType, "playtime", durationMs,
             "format", format, "sample_rate", 16000},
            // 格式3: data 字段名
            {"data", base64Audio, "encode_type", encodeType, "playtime", durationMs},
            // 格式4: 最简格式
            {"voice_data", base64Audio, "playtime", durationMs, "encode_type", encodeType},
        };

        for (Object[] fields : inlineFormats) {
            Map<String, Object> voiceItem = new LinkedHashMap<>();
            for (int i = 0; i < fields.length - 1; i += 2) {
                Object key = fields[i];
                Object val = fields[i + 1];
                if (key == null || val == null) break;
                voiceItem.put((String) key, val);
            }

            if (trySendVoiceItem(toUserId, contextToken, voiceItem)) {
                return true;
            }
            Thread.sleep(100);
        }

        log.warn("所有内联语音格式均失败");
        return false;
    }

    /**
     * 将音频格式映射到 iLink encode_type
     * <ul>
     *   <li>0 = PCM</li>
     *   <li>1 = AMR</li>
     *   <li>2 = MP3</li>
     *   <li>4 = SILK</li>
     * </ul>
     */
    private int getEncodeTypeForFormat(String format) {
        if (format == null) return 2; // 默认 MP3
        return switch (format.toLowerCase()) {
            case "pcm", "wav" -> 0;
            case "amr" -> 1;
            case "mp3", "mpeg" -> 2;
            case "silk" -> 4;
            case "ogg", "opus" -> 2; // OGG/Opus 按 MP3 处理
            default -> 2;
        };
    }

    /**
     * 使用 file_id 尝试发送语音消息（多种 voice_item 格式）
     */
    private boolean tryVoiceItemWithFileId(String toUserId, String contextToken,
                                            String fileId, int durationMs,
                                            String format, int encodeType) throws Exception {
        // 尝试多种 voice_item 格式组合
        Object[][] voiceFormats = {
            // {fileId字段, 时长字段, 格式/编码字段}
            {"file_id", "playtime", "encode_type", encodeType},
            {"file_id", "duration", "format", format},
            {"file_id", "playtime", "format", format},
            {"fileid", "playtime", "encode_type", encodeType},
            {"file_id", "playtime", "encode_type", encodeType, "format", format},
        };

        for (Object[] fields : voiceFormats) {
            Map<String, Object> voiceItem = new LinkedHashMap<>();
            voiceItem.put((String) fields[0], fileId);

            // 时长字段（同时尝试 int 和字符串类型）
            voiceItem.put((String) fields[1], durationMs);

            // 格式/编码字段
            if (fields.length >= 4) {
                if (fields[3] instanceof Integer) {
                    voiceItem.put((String) fields[2], (Integer) fields[3]);
                } else {
                    voiceItem.put((String) fields[2], fields[3]);
                }
            }

            // 如果有第5、6个参数（额外的 format 字段）
            if (fields.length >= 6) {
                voiceItem.put((String) fields[4], fields[5]);
            }

            if (trySendVoiceItem(toUserId, contextToken, voiceItem)) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    /**
     * 使用 base64 内联数据尝试发送语音消息
     */
    private boolean tryVoiceItemBase64Inline(String toUserId, String contextToken,
                                              byte[] audioData, String format,
                                              int durationMs, int encodeType) throws Exception {
        String base64Audio = Base64.getEncoder().encodeToString(audioData);
        String dataUrl = "data:audio/" + (format != null ? format : "mp3")
                       + ";base64," + base64Audio;

        // 尝试多种 voice_item 字段组合
        Object[][] inlineFormats = {
            // {field1, value1, field2, value2, ...} — 末尾 null 表示结束
            {"voice_data", base64Audio, "playtime", durationMs, "encode_type", encodeType, null},
            {"voice_data", base64Audio, "duration", durationMs, "format", format, null},
            {"data", base64Audio, "playtime", durationMs, "encode_type", encodeType, null},
            {"url", dataUrl, "playtime", durationMs, "encode_type", encodeType, null},
        };

        for (Object[] fields : inlineFormats) {
            Map<String, Object> voiceItem = new LinkedHashMap<>();
            for (int i = 0; i < fields.length - 1; i += 2) {
                Object key = fields[i];
                Object val = fields[i + 1];
                if (key == null || val == null) break;
                if (val instanceof Integer) {
                    voiceItem.put((String) key, (Integer) val);
                } else {
                    voiceItem.put((String) key, val);
                }
            }
            // 确保 duration/playtime 是 int
            for (String k : new String[]{"duration", "playtime"}) {
                if (voiceItem.containsKey(k) && !(voiceItem.get(k) instanceof Integer)) {
                    try {
                        voiceItem.put(k, Integer.parseInt(voiceItem.get(k).toString()));
                    } catch (NumberFormatException ignored) {}
                }
            }

            if (trySendVoiceItem(toUserId, contextToken, voiceItem)) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    /**
     * 作为文件消息发送音频（type=5, 兜底方案）
     * <p>
     * 先尝试 base64 内联方式（不依赖上传），失败再尝试上传方式。
     * 微信中显示为可点击播放的音频文件。
     */
    public boolean trySendAsFileMessage(String toUserId, String contextToken,
                                         byte[] audioData, String format) throws Exception {
        String url = properties.getBaseUrl() + "/ilink/bot/sendmessage";

        String fileName = "voice." + (format != null ? format : "mp3");
        String mimeType = getMimeTypeForFormat(format);
        String base64Data = Base64.getEncoder().encodeToString(audioData);
        String dataUrl = "data:" + mimeType + ";base64," + base64Data;

        // ================================================================
        // 策略 A：base64 内联文件数据（不依赖上传，最可靠）
        // ================================================================
        Object[][] inlineFormats = {
            // file_item 格式: {field, value, ...}
            {"file_name", fileName, "mime_type", mimeType, "file_data", base64Data, "file_size", audioData.length},
            {"filename", fileName, "mime_type", mimeType, "data", base64Data, "size", audioData.length},
            {"name", fileName, "type", mimeType, "content", base64Data},
            {"file_name", fileName, "url", dataUrl, "mime_type", mimeType},
        };

        for (Object[] fields : inlineFormats) {
            Map<String, Object> fileItem = new LinkedHashMap<>();
            for (int i = 0; i < fields.length - 1; i += 2) {
                Object val = fields[i + 1];
                if (val instanceof Integer) {
                    fileItem.put((String) fields[i], (Integer) val);
                } else {
                    fileItem.put((String) fields[i], val);
                }
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", 5); // TYPE_FILE
            item.put("file_item", fileItem);

            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("from_user_id", "");
            msg.put("to_user_id", toUserId);
            msg.put("client_id", generateClientId());
            msg.put("message_type", 2);
            msg.put("message_state", 2);
            msg.put("context_token", contextToken);
            msg.put("item_list", List.of(item));

            Map<String, Object> baseInfo = new LinkedHashMap<>();
            baseInfo.put("channel_version", "2.5.3");
            baseInfo.put("bot_agent", "openilink-java/1.0.0");

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("msg", msg);
            body.put("base_info", baseInfo);

            String bodyJson = objectMapper.writeValueAsString(body);
            log.info("trySendAsFileMessage(base64) body size={}, format keys={}",
                    bodyJson.length(), fileItem.keySet());

            HttpRequest request = buildRequest(url, body);
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            log.info("trySendAsFileMessage(base64) response: HTTP {} body={}",
                    response.statusCode(),
                    response.body().length() > 500
                            ? response.body().substring(0, 500) + "..." : response.body());

            if (response.statusCode() == 200) {
                JsonNode json = objectMapper.readTree(response.body());
                int ret = json.path("ret").asInt(-1);
                if (ret == 0) {
                    log.info("✅ 文件消息(base64内联)发送成功 (type=5, format={})", format);
                    return true;
                }
                log.info("文件消息(base64)被拒: ret={}, errmsg={}", ret, json.path("errmsg").asText(""));
            } else {
                log.info("文件消息(base64) HTTP {}", response.statusCode());
            }
            Thread.sleep(100);
        }

        // ================================================================
        // 策略 B：上传文件获取 file_id 再发送
        // ================================================================
        log.info("base64内联失败，尝试上传方式...");
        String fileId = uploadFile(audioData, format);
        if (fileId == null || fileId.isEmpty()) {
            log.warn("文件上传也失败，发送放弃");
            return false;
        }

        Object[][] uploadFormats = {
            {"file_id", fileId, "file_name", fileName, "mime_type", mimeType},
            {"file_id", fileId, "filename", fileName},
            {"fileid", fileId, "name", fileName},
        };

        for (Object[] fields : uploadFormats) {
            Map<String, Object> fileItem = new LinkedHashMap<>();
            for (int i = 0; i < fields.length - 1; i += 2) {
                fileItem.put((String) fields[i], fields[i + 1]);
            }
            fileItem.put("file_size", audioData.length);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", 5);
            item.put("file_item", fileItem);

            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("from_user_id", "");
            msg.put("to_user_id", toUserId);
            msg.put("client_id", generateClientId());
            msg.put("message_type", 2);
            msg.put("message_state", 2);
            msg.put("context_token", contextToken);
            msg.put("item_list", List.of(item));

            Map<String, Object> baseInfo = new LinkedHashMap<>();
            baseInfo.put("channel_version", "2.5.3");
            baseInfo.put("bot_agent", "openilink-java/1.0.0");

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("msg", msg);
            body.put("base_info", baseInfo);

            HttpRequest request = buildRequest(url, body);
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            log.info("trySendAsFileMessage(upload) response: HTTP {} body={}",
                    response.statusCode(),
                    response.body().length() > 500
                            ? response.body().substring(0, 500) + "..." : response.body());

            if (response.statusCode() == 200) {
                JsonNode json = objectMapper.readTree(response.body());
                int ret = json.path("ret").asInt(-1);
                if (ret == 0) {
                    log.info("✅ 文件消息(上传)发送成功 (type=5, format={})", format);
                    return true;
                }
                log.info("文件消息(上传)被拒: ret={}, errmsg={}", ret, json.path("errmsg").asText(""));
            }
            Thread.sleep(100);
        }

        return false;
    }

    /**
     * 使用 ffmpeg 将音频转为 SILK 格式（微信原生语音格式）
     * <p>
     * WeChat 语音消息原生使用 SILK v3 编码。将 TTS 生成的 MP3
     * 转为 SILK 可大幅提高语音消息的发送成功率。
     *
     * @param audioData 原始音频数据
     * @param format    原始格式
     * @return SILK 音频数据，转换失败返回 null
     */
    public byte[] convertAudioToSilk(byte[] audioData, String format) {
        try {
            // 检查 ffmpeg 是否可用
            ProcessBuilder checkPb = new ProcessBuilder("ffmpeg", "-version");
            checkPb.redirectErrorStream(true);
            Process checkProcess = checkPb.start();
            if (checkProcess.waitFor() != 0) {
                log.debug("ffmpeg 不可用，跳过 SILK 转换");
                return null;
            }

            java.nio.file.Path tmpDir = java.nio.file.Path.of(System.getProperty("java.io.tmpdir"));
            String ts = String.valueOf(System.currentTimeMillis());
            java.nio.file.Path inputFile = tmpDir.resolve("tts_input_" + ts + "." + (format != null ? format : "mp3"));
            java.nio.file.Path outputFile = tmpDir.resolve("tts_silk_" + ts + ".silk");

            java.nio.file.Files.write(inputFile, audioData);

            // ffmpeg -i input.mp3 -acodec pcm_s16le -ar 24000 -ac 1 -f silk output.silk
            // SILK 编码器参数: 24000Hz 采样率, mono, 16bit
            ProcessBuilder pb = new ProcessBuilder(
                    "ffmpeg", "-y",
                    "-i", inputFile.toString(),
                    "-acodec", "pcm_s16le",
                    "-ar", "24000",
                    "-ac", "1",
                    "-f", "silk",
                    outputFile.toString()
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();
            int exitCode = process.waitFor();

            byte[] result = null;
            if (exitCode == 0 && java.nio.file.Files.exists(outputFile)) {
                result = java.nio.file.Files.readAllBytes(outputFile);
                if (result != null && result.length > 0) {
                    log.info("✅ SILK 转换成功: {} → {} 字节", audioData.length, result.length);
                }
            } else {
                String errorOutput = new String(process.getInputStream().readAllBytes());
                log.debug("ffmpeg SILK 转换失败 (exit={}): {}",
                        exitCode,
                        errorOutput.length() > 200
                                ? errorOutput.substring(0, 200) : errorOutput);

                // 备选: 尝试转为 AMR (微信也支持)
                java.nio.file.Path amrFile = tmpDir.resolve("tts_amr_" + ts + ".amr");
                ProcessBuilder pb2 = new ProcessBuilder(
                        "ffmpeg", "-y",
                        "-i", inputFile.toString(),
                        "-acodec", "libopencore_amrnb",
                        "-ar", "8000",
                        "-ac", "1",
                        amrFile.toString()
                );
                pb2.redirectErrorStream(true);
                Process p2 = pb2.start();
                if (p2.waitFor() == 0 && java.nio.file.Files.exists(amrFile)) {
                    result = java.nio.file.Files.readAllBytes(amrFile);
                    log.info("✅ AMR 转换成功(备选): {} → {} 字节", audioData.length, result.length);
                }
                try { java.nio.file.Files.deleteIfExists(amrFile); } catch (Exception ignored) {}
            }

            // 清理临时文件
            try { java.nio.file.Files.deleteIfExists(inputFile); } catch (Exception ignored) {}
            try { java.nio.file.Files.deleteIfExists(outputFile); } catch (Exception ignored) {}

            return result;
        } catch (Exception e) {
            log.debug("SILK 转换异常: {}", e.getMessage());
            return null;
        }
    }

    // ================================================================
    // 语音信息提取
    // ================================================================

    /**
     * 从消息节点中提取语音信息
     * <p>
     * 返回包含语音文字 / URL / base64 数据的 Map，如果没有语音信息则返回 null。
     * <p>
     * 优先使用微信服务器已识别的文字 (voice_item.text)，
     * 其次尝试下载音频文件自行 ASR 识别。
     * <p>
     * 返回 Map 可能的 key:
     * - text:       微信服务器已识别的文字（优先使用！）
     * - url:        音频下载地址
     * - aeskey:     解密密钥
     * - format:     音频格式 (encode_type: 4=silk)
     * - duration:   语音时长（毫秒）
     * - sample_rate: 采样率
     *
     * @param msgNode getUpdates 返回的单条消息 JSON
     * @return 语音信息 Map 或 null
     */
    public java.util.Map<String, Object> extractVoiceInfo(JsonNode msgNode) {
        JsonNode itemList = msgNode.path("item_list");
        if (!itemList.isArray()) return null;

        for (JsonNode item : itemList) {
            int type = item.path("type").asInt(-1);
            if (type == 3) { // TYPE_VOICE
                Map<String, Object> info = new LinkedHashMap<>();
                JsonNode voiceItem = item.path("voice_item");
                if (voiceItem.isMissingNode()) {
                    voiceItem = item;
                }

                // ================================================================
                // ★ 优先：微信服务器已完成语音识别，直接使用 voice_item.text ★
                // ================================================================
                String recognizedText = voiceItem.path("text").asText("");
                if (!recognizedText.isBlank()) {
                    info.put("text", recognizedText);
                    int playtime = voiceItem.path("playtime").asInt(0);
                    info.put("duration", playtime);
                    log.info("🎤 微信已识别语音: \"{}\" ({}ms)", recognizedText, playtime);
                    return info;
                }

                // ================================================================
                // 微信未识别时：尝试自行下载 + ASR
                // ================================================================

                // --- 提取 media 信息（iLink 实际格式: voice_item.media.full_url） ---
                JsonNode media = voiceItem.path("media");
                String fileUrl = null;
                String aesKey = null;

                if (!media.isMissingNode()) {
                    fileUrl = media.path("full_url").asText("");
                    if (fileUrl.isEmpty()) {
                        fileUrl = media.path("url").asText("");
                    }
                    if (fileUrl.isEmpty()) {
                        fileUrl = media.path("cdn_url").asText("");
                    }
                    aesKey = media.path("aes_key").asText("");
                    if (aesKey.isEmpty()) {
                        aesKey = media.path("aeskey").asText("");
                    }

                    // encrypt_query_param 有时也可用作下载凭证
                    if (fileUrl.isEmpty()) {
                        String encryptParam = media.path("encrypt_query_param").asText("");
                        if (!encryptParam.isEmpty()) {
                            // 尝试从 full_url 备用字段获取
                            fileUrl = media.path("download_url").asText("");
                        }
                    }
                }

                // --- 也尝试直接在 voice_item 上找 URL ---
                if (fileUrl == null || fileUrl.isEmpty()) {
                    String[] urlFields = {"full_url", "url", "cdnurl", "cdn_url",
                            "file_url", "download_url", "voice_url", "audio_url"};
                    for (String field : urlFields) {
                        String val = voiceItem.path(field).asText("");
                        if (!val.isEmpty()) { fileUrl = val; break; }
                    }
                }

                // --- 提取格式 ---
                int encodeType = voiceItem.path("encode_type").asInt(-1);
                String format;
                switch (encodeType) {
                    case 4 -> format = "silk";
                    case 0 -> format = "pcm";
                    case 1 -> format = "amr";
                    case 2 -> format = "mp3";
                    default -> {
                        String fmt = voiceItem.path("format").asText("");
                        format = !fmt.isEmpty() ? fmt.toLowerCase() : "silk";
                    }
                }

                // --- 提取音频参数 ---
                int playtime = voiceItem.path("playtime").asInt(0);
                int sampleRate = voiceItem.path("sample_rate").asInt(
                        voiceItem.path("samplerate").asInt(16000));
                int bitsPerSample = voiceItem.path("bits_per_sample").asInt(16);

                // --- 提取 AES 密钥（如果还没取到） ---
                if (aesKey == null || aesKey.isEmpty()) {
                    aesKey = voiceItem.path("aeskey").asText("");
                    if (aesKey.isEmpty()) aesKey = voiceItem.path("aes_key").asText("");
                }

                // --- 构建结果 ---
                if (fileUrl != null && !fileUrl.isEmpty()) {
                    info.put("url", fileUrl);
                    info.put("format", format);
                    info.put("duration", playtime > 0 ? playtime : 0);
                    info.put("sample_rate", sampleRate);
                    info.put("bits_per_sample", bitsPerSample);
                    if (aesKey != null && !aesKey.isEmpty()) info.put("aeskey", aesKey);
                    log.info("🎤 解析到语音消息: format={}, duration={}ms, url={}",
                            format, playtime, fileUrl);
                    return info;
                }

                // --- 实在无法提取，记录字段名用于调试 ---
                log.warn("⚠️ 检测到语音消息(type=3)但无法提取: text为空, url也未找到");
                log.warn("   voice_item 字段: {}", fieldNames(voiceItem));
                if (!media.isMissingNode()) {
                    log.warn("   media 字段: {}", fieldNames(media));
                }
                return null;
            }
        }
        return null;
    }

    /** 列出 JSON 节点的所有字段名（用于调试） */
    private String fieldNames(JsonNode node) {
        if (node == null || node.isMissingNode()) return "(missing)";
        java.util.List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names.isEmpty() ? "(no fields)" : String.join(", ", names);
    }

    private String getMimeTypeForFormat(String format) {
        if (format == null) return "application/octet-stream";
        return switch (format.toLowerCase()) {
            case "mp3", "mpeg" -> "audio/mpeg";
            case "wav", "wave" -> "audio/wav";
            case "ogg", "opus" -> "audio/ogg";
            case "flac" -> "audio/flac";
            case "m4a" -> "audio/mp4";
            case "aac" -> "audio/aac";
            case "amr" -> "audio/amr";
            case "silk" -> "audio/silk";
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "mp4" -> "video/mp4";
            default -> "application/octet-stream";
        };
    }

    /**
     * 生成随机的 client_id
     */
    private String generateClientId() {
        String hex = Integer.toHexString(new Random().nextInt());
        return "openilink-java-" + hex;
    }

    // ================================================================
    // 二维码登录相关接口（无需 Token，不需要认证头）
    // ================================================================

    /**
     * 获取登录二维码
     * <p>
     * GET /ilink/bot/get_bot_qrcode?bot_type=3
     *
     * @return { qrcode: "轮询令牌", qrcode_img_content: "二维码图片URL" }
     */
    public JsonNode getBotQrCode() throws Exception {
        String url = properties.getBaseUrl() + "/ilink/bot/get_bot_qrcode?bot_type=3";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 200) {
            return objectMapper.readTree(response.body());
        }
        throw new RuntimeException("获取二维码失败: HTTP " + response.statusCode() + ", body=" + response.body());
    }

    /**
     * 轮询扫码状态
     * <p>
     * GET /ilink/bot/get_qrcode_status?qrcode={qrcode}
     *
     * @param qrcode 二维码轮询令牌
     * @return { status: "wait"|"scaned"|"confirmed"|"expired", bot_token?, ilink_bot_id?, ... }
     */
    public JsonNode getQrCodeStatus(String qrcode) throws Exception {
        String url = properties.getBaseUrl() + "/ilink/bot/get_qrcode_status?qrcode=" + qrcode;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(40))
                .header("iLink-App-ClientVersion", "1")
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 200) {
            return objectMapper.readTree(response.body());
        }
        throw new RuntimeException("查询扫码状态失败: HTTP " + response.statusCode());
    }
}
