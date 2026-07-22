package com.example.wechatbot.service;

import com.example.wechatbot.config.BotProperties;
import com.example.wechatbot.config.OpenILinkProperties;
import com.example.wechatbot.model.BotStatus;
import com.example.wechatbot.model.MessageEvent;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bot 核心服务 —— 消息接收与自动回复
 * <p>
 * 职责：
 * 1. 启动时建立长轮询连接，持续监听微信消息
 * 2. 将收到的每条消息打印到控制台
 * 3. 自动回复固定内容
 * <p>
 * SDK 使用方式：
 * <pre>{@code
 * // === OpenILink SDK 方式（推荐） ===
 * // 1. 创建客户端实例
 * OpenILinkClient client = OpenILinkClient.builder()
 *         .baseUrl(properties.getBaseUrl())
 *         .botToken(properties.getBotToken())
 *         .build();
 *
 * // 2. 注册消息处理器
 * client.onMessage(event -> {
 *     // event.getTextContent() 获取文本
 *     // event.getFromUserId() 获取发送方
 *     控制台打印消息
 *     自动回复固定内容
 * });
 *
 * // 3. 启动长轮询
 * client.start();
 *
 * // === 或者直接使用 iLink HTTP 协议（备选） ===
 * // 见 IlinkHttpClient 直接调用 iLink 接口
 * }</pre>
 *
 * @see <a href="https://github.com/openilink/openilink-sdk-java">openilink-sdk-java</a>
 * @see <a href="https://github.com/openilink/openilink-sdk-java/tree/main/examples">SDK 示例代码</a>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BotService {

    private final OpenILinkProperties openILinkProperties;
    private final BotProperties botProperties;
    private final IlinkHttpClient ilinkHttpClient;
    private final LlmService llmService;
    private final SpeechService speechService;

    private final BotStatus status = new BotStatus();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "bot-long-polling");
        t.setDaemon(true);
        return t;
    });

    private String cursor = "";                 // 长轮询游标
    private int consecutiveFailures = 0;        // 连续失败计数
    private boolean paused = false;             // 是否暂停中

    /** 最近收到的原始消息（用于调试），最多保留 20 条 */
    private final java.util.Deque<RawMessage> recentRawMessages = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private static final int MAX_RAW_MESSAGES = 20;

    /**
     * 应用启动后自动开启长轮询
     */
    @PostConstruct
    public void start() {
        if (!openILinkProperties.isEnabled()) {
            log.info("Bot 未启用，跳过启动 (openilink.enabled=false)");
            return;
        }

        // 尝试从本地文件自动加载凭证
        if (openILinkProperties.getBotToken() == null ||
            openILinkProperties.getBotToken().isBlank() ||
            "your-bot-token-here".equals(openILinkProperties.getBotToken())) {
            loadCredentialsFromFile();
        }

        if (openILinkProperties.getBotToken() == null ||
            openILinkProperties.getBotToken().isBlank() ||
            "your-bot-token-here".equals(openILinkProperties.getBotToken())) {
            log.warn("Bot Token 未配置！");
            log.info("请通过以下方式获取 token：");
            log.info("  1. 浏览器访问 http://localhost:8080/api/bot/login/qrcode 获取二维码");
            log.info("  2. 或命令行：curl -X POST http://localhost:8080/api/bot/login/qrcode");
            log.info("  3. 拿到 qrImgUrl 后，在浏览器打开或生成二维码图片用微信扫描");
            return;
        }

        running.set(true);
        status.setOnline(true);
        status.setBotTokenMasked(maskToken(openILinkProperties.getBotToken()));

        log.info("==================== Bot 启动 ====================");
        log.info("Base URL : {}", openILinkProperties.getBaseUrl());
        log.info("Bot Token: {}", status.getBotTokenMasked());
        log.info("轮询超时 : {}ms", openILinkProperties.getLongPollingTimeoutMs());
        log.info("================================================");

        // 异步启动长轮询循环
        CompletableFuture.runAsync(this::pollingLoop, scheduler);
    }

    /**
     * 长轮询主循环
     * <p>
     * 通过 iLink getUpdates 接口持续拉取新消息。
     * 收到消息 → 打印控制台 → 自动回复固定内容。
     */
    private void pollingLoop() {
        log.info("长轮询循环已启动, cursor: {}", cursor.isEmpty() ? "(初始)" : cursor);

        while (running.get()) {
            try {
                // 如果处于暂停状态，等待恢复
                if (paused) {
                    log.info("Bot 处于暂停状态，{} 分钟后自动恢复...",
                            openILinkProperties.getPauseOnSessionExpiredMinutes());
                    TimeUnit.MINUTES.sleep(openILinkProperties.getPauseOnSessionExpiredMinutes());
                    paused = false;
                    consecutiveFailures = 0;
                    continue;
                }

                // ================================================================
                // ★ 方式一：使用 OpenILink SDK（推荐）
                // ================================================================
                // OpenILinkClient client = getOrCreateClient();
                // List<MessageEvent> messages = client.getUpdates(cursor, timeoutMs);
                // handleMessages(messages);
                // cursor = client.getCurrentCursor();

                // ================================================================
                // ★ 方式二：直接使用 iLink HTTP 协议（当前使用）
                // ================================================================
                int timeoutMs = openILinkProperties.getLongPollingTimeoutMs();
                JsonNode response = ilinkHttpClient.getUpdates(cursor, timeoutMs);

                if (response != null) {
                    // getUpdates 正常响应没有 ret 字段，有 msgs + get_updates_buf 即为成功
                    int ret = response.path("ret").asInt(0); // 默认 0 表示成功

                    if (ret == 0 || ret == -1) { // -1 有可能是空响应，只要没有明确错误码都是正常的
                        // 更新游标（字段名是 get_updates_buf，带下划线）
                        String newCursor = response.path("get_updates_buf").asText("");
                        if (newCursor.isEmpty()) {
                            newCursor = response.path("getupdatesbuf").asText(""); // 兼容旧格式
                        }
                        if (!newCursor.isEmpty()) {
                            cursor = newCursor;
                            status.setCurrentCursor(cursor);
                        }

                        // 处理消息列表
                        JsonNode msgs = response.path("msgs");
                        if (msgs.isArray() && msgs.size() > 0) {
                            for (JsonNode msgNode : msgs) {
                                handleMessage(msgNode);
                            }
                        }

                        // 成功响应，重置失败计数
                        consecutiveFailures = 0;
                    } else if (ret == -14) {
                        // 会话过期，暂停
                        log.warn("会话已过期 (ret=-14)，暂停 {} 分钟",
                                openILinkProperties.getPauseOnSessionExpiredMinutes());
                        paused = true;
                    } else {
                        log.warn("getUpdates 返回异常 ret: {}, 响应: {}",
                                ret, response.toString());
                        handleFailure();
                    }
                } else {
                    // 超时（HTTP 非 200），正常情况
                    log.debug("长轮询超时，发起下一轮...");
                    consecutiveFailures = 0;
                }

            } catch (Exception e) {
                log.error("长轮询异常: {}", e.getMessage());
                handleFailure();
                sleepQuietly(openILinkProperties.getRetryIntervalSeconds());
            }
        }

        log.info("长轮询循环已停止");
        status.setOnline(false);
    }

    /**
     * 处理单条消息
     * <p>
     * 1. 打印消息到控制台
     * 2. 语音消息 → ASR 转文字
     * 3. 调用大模型生成回复（可选的 TTS 语音回复）
     */
    private void handleMessage(JsonNode msgNode) {
        try {
            // 打印原始 JSON 用于调试
            String rawJson = msgNode.toString();
            log.info("原始消息 JSON: {}", rawJson);

            // iLink getUpdates 返回的消息格式: 字段直接在 msgNode 上
            String fromUserId = msgNode.path("from_user_id").asText("");

            // 保存最近消息用于调试
            storeRawMessage(fromUserId, rawJson);
            String toUserId = msgNode.path("to_user_id").asText("");
            String contextToken = msgNode.path("context_token").asText("");
            JsonNode itemList = msgNode.path("item_list");

            // ================================================================
            // 提取文本内容（文本消息 + 语音消息）
            // ================================================================
            StringBuilder textBuilder = new StringBuilder();
            StringBuilder voiceTextBuilder = new StringBuilder(); // 语音识别结果
            boolean hasVoice = false;

            if (itemList.isArray()) {
                for (JsonNode item : itemList) {
                    int type = item.path("type").asInt(-1);
                    switch (type) {
                        case 1 -> // 文本
                            textBuilder.append(item.path("text_item").path("text").asText(""));
                        case 2 -> textBuilder.append("[图片]");
                        case 3 -> {
                            // 语音消息 —— 需要 ASR 转文字
                            hasVoice = true;
                            textBuilder.append("[语音]");
                        }
                        case 4 -> textBuilder.append("[视频]");
                        case 5 -> textBuilder.append("[文件]");
                    }
                }
            }
            String textContent = textBuilder.toString();

            // ================================================================
            // ★ 语音识别 (ASR) ★
            // ================================================================
            if (hasVoice) {
                String transcribed = transcribeVoiceMessage(msgNode, fromUserId);
                if (transcribed != null && !transcribed.isBlank()) {
                    voiceTextBuilder.append(transcribed);
                    // 将识别结果追加到文本内容中供 LLM 使用
                    if (!textContent.equals("[语音]")) {
                        textContent = textContent + " " + transcribed;
                    } else {
                        textContent = transcribed;
                    }
                }
            }

            // ================================================================
            // ★ 控制台打印消息 ★
            // ================================================================
            if (botProperties.isLogMessageToConsole()) {
                String displayText = textContent;
                if (hasVoice && voiceTextBuilder.length() > 0) {
                    displayText = textContent + " 🎤→ \"" + voiceTextBuilder + "\"";
                }

                System.out.println();
                System.out.println("╔══════════════════════════════════════════════════╗");
                System.out.println("║  📩 收到微信消息                                    ║");
                System.out.println("╠══════════════════════════════════════════════════╣");
                System.out.printf("║  发送方    : %-36s ║%n", fromUserId);
                System.out.printf("║  消息内容  : %-36s ║%n", truncate(displayText, 36));
                System.out.printf("║  接收时间  : %-36s ║%n", LocalDateTime.now().toString());
                System.out.println("╚══════════════════════════════════════════════════╝");
                System.out.println();

                log.info("📩 收到消息 | 发送方: {} | 内容: {}", fromUserId, displayText);
            }

            // 更新统计
            status.getTotalMessagesReceived().incrementAndGet();
            status.setLastMessageReceivedAt(LocalDateTime.now());

            // ================================================================
            // ★ 调用大模型生成回复 ★
            // ================================================================
            // 确定最终的输入文本（优先使用语音识别结果，其次使用原始文本）
            String finalInput;
            if (voiceTextBuilder.length() > 0) {
                // 语音消息：使用识别出来的文字
                finalInput = voiceTextBuilder.toString();
            } else if (textContent != null && !textContent.isBlank()
                    && !textContent.equals("[图片]") && !textContent.equals("[视频]")
                    && !textContent.equals("[文件]")) {
                finalInput = textContent;
            } else {
                // 纯媒体消息，无法回复
                finalInput = null;
            }

            if (finalInput != null && !finalInput.isBlank()) {
                // ================================================================
                // ★ 发送"正在输入…"状态 ★
                // 微信会在聊天顶部显示"对方正在输入..."，持续约 5-8 秒。
                // 如果 LLM 处理时间较长，后台线程每 4 秒刷新一次以保持显示。
                // ================================================================
                java.util.concurrent.atomic.AtomicBoolean typingDone = new java.util.concurrent.atomic.AtomicBoolean(false);
                java.util.concurrent.Future<?> typingFuture = null;

                if (botProperties.isSendTyping()) {
                    // 发送初始 typing 状态
                    try {
                        boolean typingSent = ilinkHttpClient.sendTyping(fromUserId, contextToken);
                        System.out.println("  ⌨️  正在输入..." + (typingSent ? " ✓" : " ✗(API返回失败)"));
                        log.info("⌨️  正在输入... → {} (sent={})", fromUserId, typingSent);
                    } catch (Exception e) {
                        System.out.println("  ⌨️  正在输入... ✗(" + e.getMessage() + ")");
                        log.warn("发送 typing 状态失败: {}", e.getMessage());
                    }

                    // 后台线程定期刷新 typing 状态（微信 typing 状态约 5-8 秒后消失）
                    // 注意：不能使用 scheduler（它被长轮询占用），必须用独立线程
                    typingFuture = CompletableFuture.runAsync(() -> {
                        int refreshCount = 0;
                        while (!typingDone.get() && refreshCount < 10) { // 最多刷新 10 次 (~40s)
                            try {
                                Thread.sleep(4000); // 每 4 秒刷新一次
                                if (!typingDone.get()) {
                                    ilinkHttpClient.sendTyping(fromUserId, contextToken);
                                    refreshCount++;
                                    log.debug("⌨️  刷新 typing ({}) → {}", refreshCount, fromUserId);
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                break;
                            } catch (Exception e) {
                                log.debug("刷新 typing 失败: {}", e.getMessage());
                                break;
                            }
                        }
                    });
                }

                // 1. 调用大模型生成回复（带对话历史）
                String replyText;
                try {
                    replyText = llmService.chat(fromUserId, finalInput);
                } finally {
                    // 停止 typing 刷新
                    typingDone.set(true);
                    if (typingFuture != null) {
                        typingFuture.cancel(false);
                    }
                }

                // 2. 大模型失败时的处理
                if (replyText == null || replyText.isBlank()) {
                    if (botProperties.isFallbackEnabled()) {
                        log.warn("大模型返回为空，使用固定回复兜底");
                        replyText = botProperties.getReplyText();
                    } else {
                        log.warn("大模型返回为空，已关闭兜底回复，跳过此消息");
                        System.out.println("  ⚠️ 大模型调用失败，已跳过回复 (fallback已关闭)");
                        System.out.println();
                        return;
                    }
                }

                // 3. TTS 合成 + 存储为 URL
                String audioUrl = null;
                if (shouldSendVoiceReply(hasVoice) && llmService.getLlmProperties().isTtsEnabled()) {
                    audioUrl = synthesizeAndStoreAudio(replyText);
                }

                // 4. 发送文字回复（如果有音频 URL 就拼在后面）
                String messageText = replyText;
                if (audioUrl != null) {
                    String fullUrl = botProperties.getAudioBaseUrl() + audioUrl;
                    // 微信里链接单独一行更容易点击
                    messageText = replyText + "\n\n↓↓ 点这里听语音回复 ↓↓\n" + fullUrl;
                }
                boolean sentText = ilinkHttpClient.sendMessageAndCount(fromUserId, contextToken, messageText);

                if (sentText) {
                    status.getTotalMessagesSent().incrementAndGet();
                    status.setLastMessageSentAt(LocalDateTime.now());

                    String extra = audioUrl != null ? " (含语音URL)" : "";
                    System.out.println("  ✅ 已自动回复 → " + fromUserId + extra);
                    System.out.println("  回复内容: " + truncate(messageText, 80));
                    System.out.println();
                    log.info("✅ 已自动回复 | 接收方: {} | 内容: {}", fromUserId, truncate(messageText, 80));
                } else {
                    log.warn("❌ 回复失败 | 接收方: {}", fromUserId);
                }
            }

        } catch (Exception e) {
            log.error("处理消息异常: {}", e.getMessage(), e);
        }
    }

    /**
     * 处理语音消息 —— 获取语音文字
     * <p>
     * 优先使用微信服务器已识别的文字 (voice_item.text)，
     * 如果没有则下载音频文件自行 ASR 识别。
     *
     * @param msgNode    原始消息 JSON
     * @param fromUserId 发送方用户 ID
     * @return 识别出的文字，失败返回 null
     */
    private String transcribeVoiceMessage(JsonNode msgNode, String fromUserId) {
        try {
            // 1. 提取语音信息
            java.util.Map<String, Object> voiceInfo = ilinkHttpClient.extractVoiceInfo(msgNode);
            if (voiceInfo == null) {
                log.warn("无法从消息中提取语音信息，发送方: {}", fromUserId);
                return null;
            }

            // ================================================================
            // ★ 优先：微信服务器已识别文字，直接使用 ★
            // ================================================================
            String wechatText = (String) voiceInfo.get("text");
            if (wechatText != null && !wechatText.isBlank()) {
                int duration = voiceInfo.get("duration") instanceof Integer
                        ? (int) voiceInfo.get("duration") : 0;
                System.out.println("  🎤 微信语音识别 (" + duration + "ms): \"" + wechatText + "\"");
                log.info("🎤 微信语音识别: \"{}\"", wechatText);
                return wechatText;
            }

            // ================================================================
            // 微信未识别：自行下载 + ASR（兜底方案）
            // ================================================================
            String audioUrl = (String) voiceInfo.get("url");
            String format = (String) voiceInfo.get("format");
            int duration = voiceInfo.get("duration") instanceof Integer
                    ? (int) voiceInfo.get("duration") : 0;

            log.info("🎤 微信未识别，自行 ASR: format={}, duration={}ms, url={}",
                    format, duration, audioUrl);

            if (audioUrl == null || audioUrl.isEmpty()) {
                log.warn("无音频下载地址，无法自行 ASR");
                return null;
            }

            // 下载音频
            byte[] audioData = ilinkHttpClient.downloadFile(audioUrl);
            if (audioData == null || audioData.length == 0) {
                log.warn("语音文件下载失败");
                return null;
            }
            log.info("语音文件下载完成: {} 字节", audioData.length);

            // SILK 格式转换
            if ("silk".equalsIgnoreCase(format) || "amr".equalsIgnoreCase(format)) {
                byte[] converted = convertSilkToWav(audioData, format);
                if (converted != null && converted.length > 0) {
                    log.info("SILK→WAV 转换: {} → {} 字节", audioData.length, converted.length);
                    audioData = converted;
                    format = "wav";
                }
            }

            // ASR 识别
            long start = System.currentTimeMillis();
            String transcribed = speechService.transcribe(audioData, format);
            long elapsed = System.currentTimeMillis() - start;

            if (transcribed != null && !transcribed.isBlank()) {
                System.out.println("  🎤 自研ASR识别 (" + elapsed + "ms): \"" + transcribed + "\"");
                log.info("🎤 自研ASR成功 ({}ms): {}", elapsed, transcribed);
                return transcribed;
            }

            log.warn("自研ASR返回空 ({}ms)", elapsed);
            return null;

        } catch (Exception e) {
            log.error("语音识别异常: {}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * 尝试将 SILK/AMR 音频转换为 WAV 格式
     * <p>
     * 微信语音消息通常使用 SILK v3 编码，大多数 ASR 服务不支持。
     * 优先使用 ffmpeg 转换，如不可用则尝试 silk-decoder。
     *
     * @param silkData SILK 或 AMR 音频数据
     * @param format   原始格式 ("silk" 或 "amr")
     * @return WAV 音频数据，转换失败返回 null
     */
    private byte[] convertSilkToWav(byte[] silkData, String format) {
        // 方案1: 使用 ffmpeg 转换
        byte[] result = convertWithFfmpeg(silkData, format);
        if (result != null) return result;

        // 方案2: 使用内置的 SILK decoder（简化版：跳过 SILK 头并尝试作为原始 PCM）
        result = convertSilkHeaderOnly(silkData);
        if (result != null) return result;

        log.warn("SILK 转换不可用（需要 ffmpeg 或 silk-decoder），将原始数据传给 ASR");
        return null;
    }

    /**
     * 使用 ffmpeg 将 SILK/AMR 转为 WAV
     */
    private byte[] convertWithFfmpeg(byte[] audioData, String format) {
        try {
            // 检查 ffmpeg 是否可用
            ProcessBuilder checkPb = new ProcessBuilder("ffmpeg", "-version");
            checkPb.redirectErrorStream(true);
            Process checkProcess = checkPb.start();
            if (checkProcess.waitFor() != 0) {
                log.debug("ffmpeg 不可用");
                return null;
            }

            // 写入临时输入文件
            java.nio.file.Path tmpDir = java.nio.file.Path.of(System.getProperty("java.io.tmpdir"));
            java.nio.file.Path inputFile = tmpDir.resolve("wechat_voice_" + System.currentTimeMillis() + "." + format);
            java.nio.file.Path outputFile = tmpDir.resolve("wechat_voice_" + System.currentTimeMillis() + ".wav");

            java.nio.file.Files.write(inputFile, audioData);

            // ffmpeg -i input.silk -acodec pcm_s16le -ar 16000 -ac 1 output.wav
            ProcessBuilder pb = new ProcessBuilder(
                    "ffmpeg", "-y",
                    "-i", inputFile.toString(),
                    "-acodec", "pcm_s16le",
                    "-ar", "16000",
                    "-ac", "1",
                    outputFile.toString()
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();
            int exitCode = process.waitFor();

            byte[] result = null;
            if (exitCode == 0) {
                result = java.nio.file.Files.readAllBytes(outputFile);
            } else {
                String errorOutput = new String(process.getInputStream().readAllBytes());
                log.debug("ffmpeg 转换失败: {}", errorOutput.length() > 200
                        ? errorOutput.substring(0, 200) : errorOutput);
            }

            // 清理临时文件
            try { java.nio.file.Files.deleteIfExists(inputFile); } catch (Exception ignored) {}
            try { java.nio.file.Files.deleteIfExists(outputFile); } catch (Exception ignored) {}

            return result;
        } catch (Exception e) {
            log.debug("ffmpeg 转换异常: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 简易 SILK→PCM 转换（仅跳过 SILK 文件头，假设内容是原始 PCM）
     * <p>
     * SILK v3 文件通常以 "#!SILK_V3" (9 字节) 开头，后面是编码的音频帧。
     * 此方法尝试跳过文件头并包装为 WAV，仅作为 ffmpeg 不可用时的备用方案。
     */
    private byte[] convertSilkHeaderOnly(byte[] silkData) {
        try {
            // SILK v3 header: "#!SILK_V3" (9 bytes)
            int headerLen = 0;
            if (silkData.length > 9
                    && silkData[0] == '#'
                    && silkData[1] == '!'
                    && silkData[2] == 'S'
                    && silkData[3] == 'I'
                    && silkData[4] == 'L'
                    && silkData[5] == 'K') {
                headerLen = 9;
                // 跳过 header，直接包装为 WAV
                byte[] pcmData = new byte[silkData.length - headerLen];
                System.arraycopy(silkData, headerLen, pcmData, 0, pcmData.length);

                // 包装为 WAV 文件
                java.io.ByteArrayOutputStream wav = new java.io.ByteArrayOutputStream();
                // RIFF header
                wav.write("RIFF".getBytes());
                wav.write(intToBytes(36 + pcmData.length));
                wav.write("WAVE".getBytes());
                // fmt chunk
                wav.write("fmt ".getBytes());
                wav.write(intToBytes(16)); // chunk size
                wav.write(shortToBytes((short) 1)); // PCM
                wav.write(shortToBytes((short) 1)); // mono
                wav.write(intToBytes(24000)); // sample rate (SILK typically 24000)
                wav.write(intToBytes(24000 * 2)); // byte rate
                wav.write(shortToBytes((short) 2)); // block align
                wav.write(shortToBytes((short) 16)); // bits per sample
                // data chunk
                wav.write("data".getBytes());
                wav.write(intToBytes(pcmData.length));
                wav.write(pcmData);

                return wav.toByteArray();
            }

            // AMR header: "#!AMR\n" (6 bytes)
            if (silkData.length > 6
                    && silkData[0] == '#'
                    && silkData[1] == '!'
                    && silkData[2] == 'A'
                    && silkData[3] == 'M'
                    && silkData[4] == 'R') {
                headerLen = 6;
                // AMR 无法简单转 PCM，跳过
                log.debug("AMR 格式需要 ffmpeg 转换");
                return null;
            }

            return null;
        } catch (Exception e) {
            log.debug("SILK header 转换异常: {}", e.getMessage());
            return null;
        }
    }

    private byte[] intToBytes(int value) {
        return new byte[] {
            (byte) (value & 0xff),
            (byte) ((value >> 8) & 0xff),
            (byte) ((value >> 16) & 0xff),
            (byte) ((value >> 24) & 0xff)
        };
    }

    private byte[] shortToBytes(short value) {
        return new byte[] {
            (byte) (value & 0xff),
            (byte) ((value >> 8) & 0xff)
        };
    }

    /**
     * 判断是否应该发送语音回复
     *
     * @param hasVoice 收到的消息是否包含语音
     * @return true 表示应该尝试发送语音回复
     */
    private boolean shouldSendVoiceReply(boolean hasVoice) {
        String mode = botProperties.getVoiceReplyMode();
        if (mode == null) mode = "voice-only";

        return switch (mode.toLowerCase()) {
            case "always" -> true;         // 每条消息都附带语音
            case "never"  -> false;        // 从不发送语音
            default       -> hasVoice;     // voice-only: 仅语音消息回复语音
        };
    }

    /**
     * TTS 合成 + 存储为本地 URL
     * <p>
     * 不依赖 iLink 上传/语音接口，直接通过 HTTP URL 提供音频。
     * 返回音频的相对路径 URL，失败返回 null。
     */
    private String synthesizeAndStoreAudio(String text) {
        long ttsStart = System.currentTimeMillis();
        try {
            log.info("🎵 TTS 合成: \"{}\"", text.length() > 50 ? text.substring(0, 50) + "..." : text);
            byte[] audioData = speechService.synthesize(text);
            long ttsElapsed = System.currentTimeMillis() - ttsStart;

            if (audioData == null || audioData.length == 0) {
                log.warn("TTS 合成返回空音频 ({}ms)", ttsElapsed);
                return null;
            }
            log.info("TTS 合成完成: {} 字节 ({}ms)", audioData.length, ttsElapsed);

            String audioPath = com.example.wechatbot.controller.BotController.storeAudio(audioData);
            log.info("✅ 音频已存储: {} ({}KB)", audioPath, audioData.length / 1024);
            return audioPath;
        } catch (Exception e) {
            log.error("TTS 合成异常: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 处理失败情况 —— 计数 + 退避
     */
    private void handleFailure() {
        consecutiveFailures++;
        status.setConsecutiveFailures(consecutiveFailures);
        log.warn("连续失败次数: {}/{}", consecutiveFailures,
                openILinkProperties.getMaxFailureCount());

        if (consecutiveFailures >= openILinkProperties.getMaxFailureCount()) {
            log.error("连续失败超过阈值！暂停 30 秒后重试...");
            sleepQuietly(30);
            consecutiveFailures = 0;
        }
    }

    /**
     * 停止 Bot 长轮询
     */
    @PreDestroy
    public void stop() {
        log.info("正在停止 Bot...");
        running.set(false);
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(40, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("Bot 已停止");
    }

    /**
     * 获取 Bot 当前运行状态
     */
    public BotStatus getStatus() {
        return status;
    }

    /** 动态更新音频 URL 前缀（bore 重启时端口会变） */
    public void setAudioBaseUrl(String url) {
        botProperties.setAudioBaseUrl(url);
        log.info("音频 URL 前缀已动态更新: {}", url);
    }

    /** 获取当前音频 URL 前缀 */
    public String getAudioBaseUrl() {
        return botProperties.getAudioBaseUrl();
    }

    /**
     * 手动重启 Bot
     */
    public synchronized void restart() {
        log.info("手动重启 Bot...");
        stop();
        sleepQuietly(2);
        cursor = "";
        consecutiveFailures = 0;
        paused = false;
        status.setOnline(false);
        start();
    }

    // ==================== 工具方法 ====================

    /**
     * 从 ~/.openilink/credentials.json 自动加载凭证
     */
    private void loadCredentialsFromFile() {
        try {
            File credFile = new File(System.getProperty("user.home"), ".openilink/credentials.json");
            if (credFile.exists()) {
                ObjectMapper mapper = new ObjectMapper();
                JsonNode cred = mapper.readTree(credFile);
                String token = cred.path("bot_token").asText();
                String botId = cred.path("ilink_bot_id").asText();
                String baseUrl = cred.path("baseurl").asText();

                if (token != null && !token.isBlank()) {
                    openILinkProperties.setBotToken(token);
                    if (botId != null && !botId.isBlank()) {
                        openILinkProperties.setIlinkBotId(botId);
                    }
                    if (baseUrl != null && !baseUrl.isBlank()) {
                        openILinkProperties.setBaseUrl(baseUrl);
                    }
                    log.info("已从 {} 自动加载凭证", credFile.getAbsolutePath());
                }
            }
        } catch (Exception e) {
            log.debug("加载本地凭证失败: {}", e.getMessage());
        }
    }

    private String maskToken(String token) {
        if (token == null || token.length() <= 8) return "***";
        return token.substring(0, 4) + "****" + token.substring(token.length() - 4);
    }

    private String truncate(String text, int maxLen) {
        if (text == null) return "";
        return text.length() <= maxLen ? text : text.substring(0, maxLen - 3) + "...";
    }

    private void sleepQuietly(long seconds) {
        try {
            TimeUnit.SECONDS.sleep(seconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ==================== 调试：最近消息 ====================

    private void storeRawMessage(String fromUserId, String rawJson) {
        RawMessage rm = new RawMessage(fromUserId, rawJson, LocalDateTime.now());
        recentRawMessages.addLast(rm);
        while (recentRawMessages.size() > MAX_RAW_MESSAGES) {
            recentRawMessages.pollFirst();
        }
    }

    /** 获取最近收到的原始消息（用于调试语音格式等） */
    public java.util.List<RawMessage> getRecentRawMessages() {
        return new java.util.ArrayList<>(recentRawMessages);
    }

    /** 原始消息记录 */
    public static class RawMessage {
        private final String fromUserId;
        private final String json;
        private final LocalDateTime receivedAt;

        RawMessage(String fromUserId, String json, LocalDateTime receivedAt) {
            this.fromUserId = fromUserId;
            this.json = json;
            this.receivedAt = receivedAt;
        }

        public String getFromUserId() { return fromUserId; }
        public String getJson() { return json; }
        public LocalDateTime getReceivedAt() { return receivedAt; }
    }
}
