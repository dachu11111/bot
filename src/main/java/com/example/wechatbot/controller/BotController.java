package com.example.wechatbot.controller;

import com.example.wechatbot.model.BotStatus;
import com.example.wechatbot.service.*;
import com.example.wechatbot.service.QrCodeLoginService.LoginSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bot 管理 REST 接口
 * <p>
 * 提供 Bot 状态查询、重启、二维码扫码登录、语音服务、对话管理等功能。
 */
@Slf4j
@RestController
@RequestMapping("/api/bot")
@RequiredArgsConstructor
public class BotController {

    private final BotService botService;
    private final QrCodeLoginService qrCodeLoginService;
    private final LlmService llmService;
    private final SpeechService speechService;
    private final ConversationHistory conversationHistory;
    private final IlinkHttpClient ilinkHttpClient;

    // ==================== Bot 状态管理 ====================

    /**
     * 获取 Bot 当前运行状态
     * <p>
     * GET /api/bot/status
     */
    @GetMapping("/status")
    public ResponseEntity<BotStatus> getStatus() {
        return ResponseEntity.ok(botService.getStatus());
    }

    /**
     * 健康检查
     * <p>
     * GET /api/bot/health
     */
    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        BotStatus status = botService.getStatus();
        return ResponseEntity.ok(Map.of(
                "status", status.isOnline() ? "UP" : "DOWN",
                "messagesReceived", status.getTotalMessagesReceived().get(),
                "messagesSent", status.getTotalMessagesSent().get(),
                "lastMessageAt", status.getLastMessageReceivedAt() != null
                        ? status.getLastMessageReceivedAt().toString() : "N/A"
        ));
    }

    /**
     * 手动重启 Bot
     * <p>
     * POST /api/bot/restart
     */
    @PostMapping("/restart")
    public ResponseEntity<Map<String, String>> restart() {
        botService.restart();
        return ResponseEntity.ok(Map.of(
                "result", "ok",
                "message", "Bot 正在重启..."
        ));
    }

    // ==================== 二维码扫码登录 ====================

    /**
     * 步骤1：获取登录二维码
     * <p>
     * POST /api/bot/login/qrcode
     * <p>
     * 返回示例：
     * <pre>
     * {
     *   "qrcode": "qrc_8f4b7b1d...",
     *   "qrImgUrl": "https://weixin.qq.com/x/AbCdEf",
     *   "status": "wait",
     *   "message": "请使用微信扫描二维码"
     * }
     * </pre>
     * <p>
     * 拿到 qrImgUrl 后：
     * - 浏览器访问：GET /api/bot/login/page?qrcode=xxx（显示二维码图片 + 实时状态）
     * - 或直接让用户用微信扫 qrImgUrl
     */
    @PostMapping("/login/qrcode")
    public ResponseEntity<Map<String, Object>> getQrCode() {
        try {
            LoginSession session = qrCodeLoginService.startLogin();
            return ResponseEntity.ok(Map.of(
                    "qrcode", session.getQrcode(),
                    "qrImgUrl", session.getQrImgUrl(),
                    "status", session.getStatus(),
                    "message", session.getMessage()
            ));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of(
                    "error", e.getMessage()
            ));
        }
    }

    /**
     * 步骤2：轮询扫码状态
     * <p>
     * GET /api/bot/login/status?qrcode=xxx
     * <p>
     * 返回示例：
     * <pre>
     * // 等待扫码
     * { "status": "wait",    "message": "等待扫码..." }
     *
     * // 已扫码，等待确认
     * { "status": "scaned",  "message": "已扫码，请在手机上确认登录" }
     *
     * // 登录成功！
     * { "status": "confirmed", "message": "登录成功！",
     *   "botToken": "ilinkbot_xxx", "ilinkBotId": "xxx@im.bot" }
     *
     * // 二维码过期
     * { "status": "expired", "message": "二维码已过期" }
     * </pre>
     */
    @GetMapping("/login/status")
    public ResponseEntity<Map<String, Object>> getLoginStatus(@RequestParam String qrcode) {
        LoginSession session = qrCodeLoginService.getStatus(qrcode);
        if (session == null) {
            return ResponseEntity.notFound().build();
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("status", session.getStatus());
        result.put("message", session.getMessage());
        if ("confirmed".equals(session.getStatus())) {
            result.put("botToken", session.getBotToken());
            result.put("ilinkBotId", session.getIlinkBotId());
            result.put("ilinkUserId", session.getIlinkUserId());
        }
        return ResponseEntity.ok(result);
    }

    /**
     * 扫码登录页面（浏览器直接打开，显示二维码 + 实时状态轮询）
     * <p>
     * GET /api/bot/login/page?qrcode=xxx
     */
    @GetMapping(value = "/login/page", produces = "text/html;charset=UTF-8")
    public ResponseEntity<String> loginPage(@RequestParam String qrcode) {
        LoginSession session = qrCodeLoginService.getStatus(qrcode);
        if (session == null) {
            return ResponseEntity.ok("<h2>二维码不存在或已过期，请重新获取</h2>");
        }

        String html = """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                    <meta charset="UTF-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1.0">
                    <title>微信 ClawBot 扫码登录</title>
                    <style>
                        * { margin: 0; padding: 0; box-sizing: border-box; }
                        body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                               background: #f5f5f5; display: flex; justify-content: center;
                               align-items: center; min-height: 100vh; }
                        .container { background: white; border-radius: 16px; padding: 40px;
                                     box-shadow: 0 4px 24px rgba(0,0,0,0.1); text-align: center;
                                     max-width: 400px; width: 90%; }
                        h2 { color: #333; margin-bottom: 8px; }
                        .subtitle { color: #999; font-size: 14px; margin-bottom: 24px; }
                        .qrcode-box { border: 2px solid #e0e0e0; border-radius: 12px; padding: 16px;
                                      display: inline-block; margin-bottom: 24px; }
                        .qrcode-box img { width: 200px; height: 200px; display: block; }
                        .status { font-size: 18px; font-weight: 600; padding: 12px 24px;
                                  border-radius: 8px; display: inline-block; }
                        .status.wait { background: #fff3e0; color: #e65100; }
                        .status.scaned { background: #e3f2fd; color: #1565c0; }
                        .status.confirmed { background: #e8f5e9; color: #2e7d32; }
                        .status.expired, .status.timeout { background: #ffebee; color: #c62828; }
                        .info { margin-top: 16px; font-size: 14px; color: #666; }
                        .info code { background: #f5f5f5; padding: 2px 6px; border-radius: 4px;
                                     font-size: 12px; word-break: break-all; }
                        .spinner { display: inline-block; width: 20px; height: 20px; border: 3px solid #e0e0e0;
                                   border-top-color: #07c160; border-radius: 50%%; animation: spin 0.8s linear infinite;
                                   vertical-align: middle; margin-right: 8px; }
                        @keyframes spin { to { transform: rotate(360deg); } }
                    </style>
                </head>
                <body>
                <div class="container">
                    <h2>🟢 微信 ClawBot 登录</h2>
                    <p class="subtitle">请使用微信扫描下方二维码</p>
                    <div class="qrcode-box">
                        <img src="%s" alt="微信扫码登录二维码" id="qrcodeImg">
                    </div>
                    <div id="statusBox" class="status wait">
                        <span class="spinner" id="spinner"></span>
                        <span id="statusText">等待扫码...</span>
                    </div>
                    <div class="info" id="infoBox"></div>
                </div>
                <script>
                    const qrcode = '%s';
                    const statusBox = document.getElementById('statusBox');
                    const statusText = document.getElementById('statusText');
                    const spinner = document.getElementById('spinner');
                    const infoBox = document.getElementById('infoBox');

                    const statusMap = {
                        'wait':    { cls: 'wait',      text: '等待扫码...' },
                        'scaned':  { cls: 'scaned',    text: '已扫码，请在手机上确认登录' },
                        'confirmed': { cls: 'confirmed', text: '✅ 登录成功！' },
                        'expired': { cls: 'expired',   text: '❌ 二维码已过期，请刷新页面' },
                        'timeout': { cls: 'timeout',   text: '⏰ 登录超时，请刷新页面' }
                    };

                    function poll() {
                        fetch('/api/bot/login/status?qrcode=' + qrcode)
                            .then(r => r.json())
                            .then(data => {
                                const info = statusMap[data.status] || { cls: 'wait', text: data.message };
                                statusBox.className = 'status ' + info.cls;
                                statusText.textContent = info.text;

                                if (data.status === 'confirmed') {
                                    spinner.style.display = 'none';
                                    infoBox.innerHTML =
                                        '<p style="color:#2e7d32;font-weight:600;">🎉 登录成功！</p>' +
                                        '<p>Bot Token:</p><code>' + data.botToken + '</code>' +
                                        '<p style="margin-top:8px;">Bot ID:</p><code>' + data.ilinkBotId + '</code>' +
                                        '<p style="margin-top:8px;">User ID:</p><code>' + data.ilinkUserId + '</code>' +
                                        '<p style="margin-top:16px;color:#07c160;">凭证已保存，请重启应用生效</p>';
                                    return;
                                }
                                if (data.status === 'expired' || data.status === 'timeout') {
                                    spinner.style.display = 'none';
                                    return;
                                }
                                setTimeout(poll, 1500);
                            });
                    }
                    poll();
                </script>
                </body>
                </html>
                """.formatted(session.getQrImgUrl(), qrcode);

        return ResponseEntity.ok(html);
    }

    /**
     * 热加载凭证（扫码登录后无需重启即可应用新 Token）
     * <p>
     * POST /api/bot/login/apply?qrcode=xxx
     */
    @PostMapping("/login/apply")
    public ResponseEntity<Map<String, Object>> applyCredentials(@RequestParam String qrcode) {
        LoginSession session = qrCodeLoginService.getStatus(qrcode);
        if (session == null || !"confirmed".equals(session.getStatus())) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "登录未完成，无法应用凭证"
            ));
        }
        botService.restart();
        return ResponseEntity.ok(Map.of(
                "result", "ok",
                "message", "凭证已热加载，Bot 已重启"
        ));
    }

    // ==================== 大模型测试 ====================

    /**
     * 测试大模型连接
     * <p>
     * POST /api/bot/llm/test
     * Body: { "message": "你好" }
     */
    @PostMapping("/llm/test")
    public ResponseEntity<Map<String, Object>> testLlm(@RequestBody Map<String, String> body) {
        String message = body.getOrDefault("message", "你好，请用一句话介绍你自己");
        String userId = body.getOrDefault("userId", "test-user-001");
        long start = System.currentTimeMillis();
        String reply = llmService.chat(userId, message);
        long elapsed = System.currentTimeMillis() - start;

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("success", reply != null && !reply.isBlank());
        result.put("elapsedMs", elapsed);
        result.put("userId", userId);
        result.put("userMessage", message);
        result.put("reply", reply != null ? reply : "(大模型返回为空，请查看应用日志)");

        if (reply == null || reply.isBlank()) {
            result.put("hint", "大模型调用失败，请检查 llm.api-key 和 llm.base-url 配置，以及应用日志中的错误信息");
        }

        return ResponseEntity.ok(result);
    }

    /**
     * 清除对话历史
     * <p>
     * DELETE /api/bot/llm/history?userId=xxx
     */
    @DeleteMapping("/llm/history")
    public ResponseEntity<Map<String, Object>> clearHistory(@RequestParam(defaultValue = "test-user-001") String userId) {
        llmService.clearHistory(userId);
        return ResponseEntity.ok(Map.of(
                "result", "ok",
                "message", "对话历史已清除",
                "userId", userId
        ));
    }

    /**
     * 大模型健康检查 —— 诊断 API 连通性
     * <p>
     * GET /api/bot/llm/health
     */
    @GetMapping("/llm/health")
    public ResponseEntity<Map<String, Object>> llmHealth() {
        return ResponseEntity.ok(llmService.healthCheck());
    }

    // ==================== 语音服务 (ASR / TTS) ====================

    /**
     * ASR 语音识别健康检查
     * <p>
     * GET /api/bot/speech/asr/health
     */
    @GetMapping("/speech/asr/health")
    public ResponseEntity<Map<String, Object>> asrHealth() {
        return ResponseEntity.ok(speechService.asrHealthCheck());
    }

    /**
     * TTS 语音合成健康检查
     * <p>
     * GET /api/bot/speech/tts/health
     */
    @GetMapping("/speech/tts/health")
    public ResponseEntity<Map<String, Object>> ttsHealth() {
        return ResponseEntity.ok(speechService.ttsHealthCheck());
    }

    /**
     * TTS 语音合成测试 —— 将文字转为语音并返回音频文件
     * <p>
     * POST /api/bot/speech/tts/test
     * Body: { "text": "你好，这是一条测试消息" }
     * <p>
     * 返回 MP3 音频文件（Content-Type: audio/mpeg）
     */
    @PostMapping("/speech/tts/test")
    public ResponseEntity<?> testTts(@RequestBody Map<String, String> body) {
        String text = body.getOrDefault("text", "你好，这是一条来自微信 Bot 的语音测试消息。");
        if (text.length() > 500) {
            text = text.substring(0, 500);
        }

        long start = System.currentTimeMillis();
        byte[] audioData = speechService.synthesize(text);
        long elapsed = System.currentTimeMillis() - start;

        if (audioData != null && audioData.length > 0) {
            return ResponseEntity.ok()
                    .header("Content-Type", "audio/mpeg")
                    .header("Content-Length", String.valueOf(audioData.length))
                    .header("X-TTS-Elapsed-Ms", String.valueOf(elapsed))
                    .header("X-TTS-Text-Length", String.valueOf(text.length()))
                    .body(audioData);
        }

        return ResponseEntity.internalServerError().body(Map.of(
                "error", "TTS 合成失败，请查看应用日志",
                "elapsedMs", elapsed,
                "text", text.length() > 50 ? text.substring(0, 50) + "..." : text
        ));
    }

    /**
     * TTS 语音合成 —— 返回 Base64 编码的音频数据（方便在 JSON 中传输）
     * <p>
     * POST /api/bot/speech/tts/base64
     * Body: { "text": "你好" }
     */
    @PostMapping("/speech/tts/base64")
    public ResponseEntity<Map<String, Object>> testTtsBase64(@RequestBody Map<String, String> body) {
        String text = body.getOrDefault("text", "你好，这是一条语音测试。");
        if (text.length() > 500) {
            text = text.substring(0, 500);
        }

        long start = System.currentTimeMillis();
        byte[] audioData = speechService.synthesize(text);
        long elapsed = System.currentTimeMillis() - start;

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("success", audioData != null && audioData.length > 0);
        result.put("elapsedMs", elapsed);
        result.put("text", text);
        result.put("audioSize", audioData != null ? audioData.length : 0);
        result.put("format", "mp3");
        if (audioData != null) {
            result.put("audioBase64", java.util.Base64.getEncoder().encodeToString(audioData));
        }

        return ResponseEntity.ok(result);
    }

    /**
     * 测试完整的语音识别+合成链路（需要提供音频 URL）
     * <p>
     * POST /api/bot/speech/asr/test
     * Body: { "audioUrl": "https://example.com/audio.mp3", "format": "mp3" }
     */
    @PostMapping("/speech/asr/test")
    public ResponseEntity<Map<String, Object>> testAsr(@RequestBody Map<String, String> body) {
        String audioUrl = body.get("audioUrl");
        String format = body.getOrDefault("format", "mp3");

        if (audioUrl == null || audioUrl.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "请提供 audioUrl 参数（音频文件的下载地址）"
            ));
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        long start = System.currentTimeMillis();

        try {
            byte[] audioData = ilinkHttpClient.downloadFile(audioUrl);

            if (audioData == null || audioData.length == 0) {
                result.put("success", false);
                result.put("error", "音频文件下载失败");
                result.put("elapsedMs", System.currentTimeMillis() - start);
                return ResponseEntity.ok(result);
            }

            result.put("audioSize", audioData.length);

            String transcribed = speechService.transcribe(audioData, format);
            long elapsed = System.currentTimeMillis() - start;

            result.put("success", transcribed != null && !transcribed.isBlank());
            result.put("elapsedMs", elapsed);
            result.put("transcribedText", transcribed != null ? transcribed : "(识别失败)");
            result.put("format", format);

        } catch (Exception e) {
            result.put("success", false);
            result.put("error", e.getMessage());
            result.put("elapsedMs", System.currentTimeMillis() - start);
        }

        return ResponseEntity.ok(result);
    }

    // ==================== 音频 URL 服务 ====================

    /** 内存中存储最近的 TTS 音频（id → bytes） */
    private static final ConcurrentHashMap<String, byte[]> audioStore = new ConcurrentHashMap<>();
    private static final int MAX_AUDIO_STORE = 50;

    /**
     * 存储音频并返回访问 URL
     */
    public static String storeAudio(byte[] audioData) {
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        audioStore.put(id, audioData);
        // 清理旧音频
        if (audioStore.size() > MAX_AUDIO_STORE) {
            String oldest = audioStore.keys().nextElement();
            audioStore.remove(oldest);
        }
        return "/api/bot/audio/" + id + ".mp3";
    }

    /**
     * 获取已存储的音频文件（支持 HTTP Range 断点续传）
     * <p>
     * GET /api/bot/audio/{id}.mp3
     * <p>
     * 移动端浏览器需要 Range 请求支持才能流畅播放音频。
     */
    @GetMapping("/audio/{filename}")
    public ResponseEntity<?> getAudio(@PathVariable String filename,
                                       @RequestHeader(value = "Range", required = false) String rangeHeader) {
        String id = filename.replace(".mp3", "").replace(".wav", "");
        byte[] audioData = audioStore.get(id);
        if (audioData == null) {
            return ResponseEntity.notFound().build();
        }

        int totalSize = audioData.length;

        // === HTTP Range 请求处理（断点续传，手机浏览器必须） ===
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            try {
                String rangeValue = rangeHeader.substring("bytes=".length());
                String[] parts = rangeValue.split("-");
                long start = Long.parseLong(parts[0]);
                long end = parts.length > 1 && !parts[1].isEmpty()
                        ? Long.parseLong(parts[1])
                        : totalSize - 1;

                // 边界检查
                if (start >= totalSize) {
                    return ResponseEntity.status(416)
                            .header("Content-Range", "bytes */" + totalSize)
                            .build();
                }
                end = Math.min(end, totalSize - 1);
                int length = (int) (end - start + 1);

                byte[] partialData = new byte[length];
                System.arraycopy(audioData, (int) start, partialData, 0, length);

                log.debug("音频 Range: bytes={}-{}/{} ({}KB)", start, end, totalSize, length / 1024);

                return ResponseEntity.status(206)
                        .header("Content-Type", "audio/mpeg")
                        .header("Content-Length", String.valueOf(length))
                        .header("Content-Range", "bytes " + start + "-" + end + "/" + totalSize)
                        .header("Accept-Ranges", "bytes")
                        .header("Cache-Control", "max-age=3600")
                        .body(partialData);
            } catch (NumberFormatException e) {
                log.debug("Range 解析失败: {}", rangeHeader);
            }
        }

        // === 完整文件响应 ===
        return ResponseEntity.ok()
                .header("Content-Type", "audio/mpeg")
                .header("Content-Length", String.valueOf(totalSize))
                .header("Accept-Ranges", "bytes")
                .header("Cache-Control", "max-age=3600, public")
                .header("X-Content-Duration", String.valueOf(speechService.estimateMp3Duration(audioData) / 1000))
                .body(audioData);
    }

    /**
     * 测试语音发送 —— TTS 合成 + 发送到指定用户
     * <p>
     * POST /api/bot/speech/tts/send
     * Body: { "text": "你好这是测试", "toUserId": "wxid_xxx", "contextToken": "xxx" }
     * <p>
     * 如果不提供 toUserId，则只合成不发送（返回音频 base64）。
     */
    @PostMapping("/speech/tts/send")
    public ResponseEntity<Map<String, Object>> testTtsSend(@RequestBody Map<String, String> body) {
        String text = body.getOrDefault("text", "你好，这是一条来自 Bot 的语音测试消息。");
        String toUserId = body.get("toUserId");
        String contextToken = body.getOrDefault("contextToken", "");

        if (text.length() > 500) {
            text = text.substring(0, 500);
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        long start = System.currentTimeMillis();

        // 1. TTS 合成
        byte[] audioData = speechService.synthesize(text);
        long ttsElapsed = System.currentTimeMillis() - start;

        result.put("ttsSuccess", audioData != null && audioData.length > 0);
        result.put("ttsElapsedMs", ttsElapsed);
        result.put("audioSize", audioData != null ? audioData.length : 0);
        result.put("audioFormat", "mp3");

        if (audioData == null || audioData.length == 0) {
            result.put("error", "TTS 合成失败");
            return ResponseEntity.ok(result);
        }

        // 估算时长
        int durationMs = speechService.estimateMp3Duration(audioData);
        result.put("estimatedDurationMs", durationMs);

        // 2. 如果提供了 toUserId，尝试发送
        if (toUserId != null && !toUserId.isBlank()) {
            try {
                long sendStart = System.currentTimeMillis();
                boolean sent = ilinkHttpClient.sendVoiceMessage(
                        toUserId, contextToken, audioData, "mp3", durationMs);
                long sendElapsed = System.currentTimeMillis() - sendStart;

                result.put("sendSuccess", sent);
                result.put("sendElapsedMs", sendElapsed);
                if (!sent) {
                    result.put("sendError", "所有语音发送策略均失败，请查看应用日志了解详情");
                }

                // 也尝试 SILK 格式
                if (!sent) {
                    byte[] silkData = ilinkHttpClient.convertAudioToSilk(audioData, "mp3");
                    if (silkData != null && silkData.length > 0) {
                        int silkDurationMs = silkData.length / 32; // SILK ~32 bytes/ms
                        log.info("尝试使用 SILK 格式重试...");
                        boolean sentSilk = ilinkHttpClient.sendVoiceMessage(
                                toUserId, contextToken, silkData, "silk", silkDurationMs);
                        result.put("silkSendSuccess", sentSilk);
                    }
                }
            } catch (Exception e) {
                result.put("sendSuccess", false);
                result.put("sendError", e.getMessage());
                log.error("语音发送测试异常: {}", e.getMessage(), e);
            }
        } else {
            // 不发送，返回 base64
            result.put("audioBase64", java.util.Base64.getEncoder().encodeToString(audioData));
            result.put("note", "未提供 toUserId，仅返回音频 base64。如需发送请提供 toUserId 和 contextToken。");
        }

        result.put("totalElapsedMs", System.currentTimeMillis() - start);
        return ResponseEntity.ok(result);
    }

    // ==================== 对话历史管理 ====================

    /**
     * 查看对话历史统计
     * <p>
     * GET /api/bot/conversations
     */
    @GetMapping("/conversations")
    public ResponseEntity<Map<String, Object>> conversationStats() {
        return ResponseEntity.ok(Map.of(
                "activeConversations", conversationHistory.activeCount()
        ));
    }

    /**
     * 手动持久化对话历史到磁盘
     * <p>
     * POST /api/bot/conversations/persist
     */
    @PostMapping("/conversations/persist")
    public ResponseEntity<Map<String, Object>> persistConversations() {
        conversationHistory.persistNow();
        return ResponseEntity.ok(Map.of(
                "result", "ok",
                "message", "对话历史已持久化到磁盘",
                "activeConversations", conversationHistory.activeCount()
        ));
    }

    // ==================== 动态配置 ====================

    /**
     * 动态更新音频 URL 前缀（bore 重启后端口会变）
     * <p>
     * POST /api/bot/config/audio-base-url
     * Body: { "url": "http://bore.pub:47718" }
     */
    @PostMapping("/config/audio-base-url")
    public ResponseEntity<Map<String, Object>> setAudioBaseUrl(@RequestBody Map<String, String> body) {
        String newUrl = body.get("url");
        if (newUrl == null || newUrl.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "url 不能为空"));
        }
        botService.setAudioBaseUrl(newUrl);
        log.info("音频 URL 前缀已更新: {}", newUrl);
        return ResponseEntity.ok(Map.of("result", "ok", "audioBaseUrl", newUrl));
    }

    /**
     * 查看当前音频 URL 前缀
     */
    @GetMapping("/config/audio-base-url")
    public ResponseEntity<Map<String, Object>> getAudioBaseUrl() {
        return ResponseEntity.ok(Map.of("audioBaseUrl", botService.getAudioBaseUrl()));
    }

    // ==================== 调试端点 ====================

    /**
     * 查看最近收到的原始消息 JSON（用于调试语音消息格式等）
     * <p>
     * GET /api/bot/debug/recent-messages?count=5
     */
    @GetMapping("/debug/recent-messages")
    public ResponseEntity<java.util.List<Map<String, Object>>> recentMessages(
            @RequestParam(defaultValue = "5") int count) {
        var messages = botService.getRecentRawMessages();
        int limit = Math.min(count, messages.size());
        var result = new java.util.ArrayList<Map<String, Object>>();

        // 从最新的开始返回
        for (int i = messages.size() - 1; i >= messages.size() - limit; i--) {
            var msg = messages.get(i);
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("fromUserId", msg.getFromUserId());
            item.put("receivedAt", msg.getReceivedAt().toString());
            // 尝试解析 JSON 以便更易读
            try {
                item.put("json", new com.fasterxml.jackson.databind.ObjectMapper().readTree(msg.getJson()));
            } catch (Exception e) {
                item.put("json", msg.getJson());
            }
            result.add(item);
        }
        return ResponseEntity.ok(result);
    }

    /**
     * 查看最近一条包含语音的消息（调试语音格式用）
     * <p>
     * GET /api/bot/debug/last-voice
     */
    @GetMapping("/debug/last-voice")
    public ResponseEntity<Map<String, Object>> lastVoiceMessage() {
        var messages = botService.getRecentRawMessages();
        // 从最新开始找包含 type=3 (语音) 的消息
        for (int i = messages.size() - 1; i >= 0; i--) {
            var msg = messages.get(i);
            if (msg.getJson().contains("\"type\":3") || msg.getJson().contains("\"type\": 3")) {
                Map<String, Object> result = new java.util.LinkedHashMap<>();
                result.put("fromUserId", msg.getFromUserId());
                result.put("receivedAt", msg.getReceivedAt().toString());
                try {
                    result.put("json", new com.fasterxml.jackson.databind.ObjectMapper().readTree(msg.getJson()));
                } catch (Exception e) {
                    result.put("json", msg.getJson());
                }
                return ResponseEntity.ok(result);
            }
        }
        return ResponseEntity.ok(Map.of("message", "未找到语音消息，请先发送一条语音"));
    }

}
