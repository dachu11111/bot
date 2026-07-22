package com.example.wechatbot.model;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bot 运行状态
 * <p>
 * 用于 /status 接口返回当前 Bot 的连接状态和统计信息。
 */
@Data
public class BotStatus {

    /** Bot 是否在线 */
    private boolean online;

    /** Bot Token（脱敏显示） */
    private String botTokenMasked;

    /** 长轮询游标位置 */
    private String currentCursor;

    /** 接收消息总数 */
    private AtomicLong totalMessagesReceived = new AtomicLong(0);

    /** 发送消息总数 */
    private AtomicLong totalMessagesSent = new AtomicLong(0);

    /** 最后一次收到消息的时间 */
    private LocalDateTime lastMessageReceivedAt;

    /** 最后一次发送消息的时间 */
    private LocalDateTime lastMessageSentAt;

    /** 连续失败次数 */
    private int consecutiveFailures;

    /** 是否处于暂停状态（errcode=-14） */
    private boolean paused;
}
