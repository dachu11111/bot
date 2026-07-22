package com.example.wechatbot.service;

import com.example.wechatbot.config.OpenILinkProperties;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.FileWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 二维码扫码登录服务
 * <p>
 * 流程：
 * 1. 调用 getBotQrCode() 获取二维码 + qrcode 令牌
 * 2. 后台轮询 getQrCodeStatus(qrcode) 等待用户扫码
 * 3. 扫码确认后拿到 bot_token + ilink_bot_id
 * 4. 自动写入 application.yml 并持久化到本地文件
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QrCodeLoginService {

    private final IlinkHttpClient ilinkHttpClient;
    private final OpenILinkProperties properties;
    private final BotService botService;

    /** 登录状态缓存 */
    private final ConcurrentHashMap<String, LoginSession> sessions = new ConcurrentHashMap<>();

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "qr-login");
        t.setDaemon(true);
        return t;
    });

    /**
     * 发起扫码登录
     *
     * @return 登录会话（含二维码信息）
     */
    public LoginSession startLogin() throws Exception {
        // 1. 获取二维码
        JsonNode qrResp = ilinkHttpClient.getBotQrCode();
        String qrcode = qrResp.path("qrcode").asText();
        String qrImgUrl = qrResp.path("qrcode_img_content").asText();

        if (qrcode.isEmpty()) {
            throw new RuntimeException("获取二维码失败: qrcode 为空, 响应=" + qrResp);
        }

        LoginSession session = new LoginSession();
        session.setQrcode(qrcode);
        session.setQrImgUrl(qrImgUrl);
        session.setStatus("wait");
        session.setMessage("请使用微信扫描二维码");

        sessions.put(qrcode, session);

        // 2. 后台轮询扫码状态
        scheduler.execute(() -> pollQrCodeStatus(qrcode));

        log.info("二维码已生成, qrcode={}, imgUrl={}", qrcode, qrImgUrl);
        return session;
    }

    /**
     * 查询登录状态
     */
    public LoginSession getStatus(String qrcode) {
        return sessions.get(qrcode);
    }

    /**
     * 后台轮询扫码状态
     */
    private void pollQrCodeStatus(String qrcode) {
        LoginSession session = sessions.get(qrcode);
        if (session == null) return;

        int maxRetries = 120; // 最多轮询 120 次（约 2 分钟）
        int retries = 0;

        while (retries < maxRetries) {
            try {
                JsonNode statusResp = ilinkHttpClient.getQrCodeStatus(qrcode);
                String status = statusResp.path("status").asText();

                log.debug("扫码状态轮询 [{}/{}]: status={}", retries + 1, maxRetries, status);

                switch (status) {
                    case "wait":
                        session.setStatus("wait");
                        session.setMessage("等待扫码...");
                        retries++;
                        TimeUnit.SECONDS.sleep(2);
                        break;

                    case "scaned":
                        session.setStatus("scaned");
                        session.setMessage("已扫码，请在手机上确认登录");
                        retries++;
                        TimeUnit.SECONDS.sleep(1);
                        break;

                    case "confirmed":
                        // 扫码成功！
                        String botToken = statusResp.path("bot_token").asText();
                        String ilinkBotId = statusResp.path("ilink_bot_id").asText();
                        String ilinkUserId = statusResp.path("ilink_user_id").asText();
                        String baseUrl = statusResp.path("baseurl").asText();

                        session.setStatus("confirmed");
                        session.setMessage("登录成功！");
                        session.setBotToken(botToken);
                        session.setIlinkBotId(ilinkBotId);
                        session.setIlinkUserId(ilinkUserId);
                        session.setBaseUrl(baseUrl);

                        // 自动保存凭证
                        saveCredentials(session);

                        log.info("==================== 扫码登录成功 ====================");
                        log.info("Bot Token  : {}", botToken);
                        log.info("Bot ID     : {}", ilinkBotId);
                        log.info("User ID    : {}", ilinkUserId);
                        log.info("Base URL   : {}", baseUrl);
                        log.info("凭证已保存到: ~/.openilink/credentials.json");
                        log.info("请重启应用以使用新凭证，或调用 POST /api/bot/login/apply 热加载");
                        log.info("====================================================");
                        return; // 登录成功，退出轮询

                    case "expired":
                        session.setStatus("expired");
                        session.setMessage("二维码已过期，请重新获取");
                        log.warn("二维码已过期: qrcode={}", qrcode);
                        return; // 过期，退出轮询

                    default:
                        log.warn("未知扫码状态: {}", status);
                        retries++;
                        TimeUnit.SECONDS.sleep(2);
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.error("轮询扫码状态异常: {}", e.getMessage());
                retries++;
                try {
                    TimeUnit.SECONDS.sleep(3);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        // 超时
        session.setStatus("timeout");
        session.setMessage("登录超时，请重新获取二维码");
        log.warn("扫码登录超时: qrcode={}", qrcode);
    }

    /**
     * 保存凭证到本地文件
     */
    private void saveCredentials(LoginSession session) {
        try {
            // 1. 保存到 ~/.openilink/credentials.json
            Path dir = Path.of(System.getProperty("user.home"), ".openilink");
            Files.createDirectories(dir);
            File credFile = dir.resolve("credentials.json").toFile();

            String json = String.format("""
                    {
                      "bot_token": "%s",
                      "ilink_bot_id": "%s",
                      "ilink_user_id": "%s",
                      "baseurl": "%s",
                      "saved_at": "%s"
                    }
                    """,
                    session.getBotToken(),
                    session.getIlinkBotId(),
                    session.getIlinkUserId(),
                    session.getBaseUrl() != null ? session.getBaseUrl() : "https://ilinkai.weixin.qq.com",
                    java.time.LocalDateTime.now().toString()
            );

            try (FileWriter fw = new FileWriter(credFile)) {
                fw.write(json);
            }

            log.info("凭证已保存到: {}", credFile.getAbsolutePath());

            // 2. 同步更新 properties (内存中)
            properties.setBotToken(session.getBotToken());
            properties.setIlinkBotId(session.getIlinkBotId());
            if (session.getBaseUrl() != null && !session.getBaseUrl().isEmpty()) {
                properties.setBaseUrl(session.getBaseUrl());
            }

        } catch (Exception e) {
            log.error("保存凭证失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 扫码登录会话
     */
    @lombok.Data
    public static class LoginSession {
        private String qrcode;
        private String qrImgUrl;
        private String status;       // wait | scaned | confirmed | expired | timeout
        private String message;
        private String botToken;
        private String ilinkBotId;
        private String ilinkUserId;
        private String baseUrl;
    }
}
