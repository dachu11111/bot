package com.example.wechatbot.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.FileWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 用户对话历史管理器 —— 内存存储 + 磁盘持久化，支持多轮对话
 * <p>
 * 为每个用户保留最近 N 轮对话记录，使大模型能够"记住"上下文。
 * 超过时间窗口或数量上限的旧消息会被自动清除，防止内存泄漏。
 * <p>
 * 对话历史持久化到 ~/.openilink/conversations.json，应用重启后自动恢复。
 */
@Slf4j
@Component
public class ConversationHistory {

    /** 每个用户最多保留的消息条数（一问一答算 2 条） */
    private static final int MAX_MESSAGES_PER_USER = 20;

    /** 对话过期时间（毫秒），超时未活动自动清除 */
    private static final long EXPIRE_MS = 1_800_000; // 30 分钟

    /** 定期清理间隔（毫秒） */
    private static final long CLEANUP_INTERVAL_MS = 300_000; // 5 分钟

    /** 持久化文件路径 */
    private static final String PERSIST_FILE = System.getProperty("user.home")
            + File.separator + ".openilink" + File.separator + "conversations.json";

    /** 持久化防抖间隔（毫秒），避免频繁写盘 */
    private static final long PERSIST_DEBOUNCE_MS = 3_000; // 3 秒

    /** userId → 对话消息列表 */
    private final ConcurrentHashMap<String, Deque<Message>> conversations = new ConcurrentHashMap<>();

    /** 上次清理时间 */
    private volatile long lastCleanup = System.currentTimeMillis();

    /** 上次持久化时间 */
    private volatile long lastPersist = 0;

    /** 是否有待写入的数据 */
    private final AtomicInteger dirtyCount = new AtomicInteger(0);

    private final ObjectMapper objectMapper;

    public ConversationHistory() {
        this.objectMapper = new ObjectMapper();
        this.objectMapper.enable(SerializationFeature.INDENT_OUTPUT);
    }

    /**
     * 应用启动时从磁盘加载对话历史
     */
    @PostConstruct
    public void loadFromDisk() {
        try {
            File file = new File(PERSIST_FILE);
            if (!file.exists()) {
                log.info("对话历史文件不存在，跳过加载: {}", PERSIST_FILE);
                return;
            }

            String json = Files.readString(file.toPath());
            if (json == null || json.isBlank()) {
                log.info("对话历史文件为空，跳过加载");
                return;
            }

            Map<String, List<Message>> loaded = objectMapper.readValue(json,
                    new TypeReference<Map<String, List<Message>>>() {});

            if (loaded == null || loaded.isEmpty()) {
                log.info("对话历史文件无数据");
                return;
            }

            int totalMessages = 0;
            long now = System.currentTimeMillis();
            for (Map.Entry<String, List<Message>> entry : loaded.entrySet()) {
                String userId = entry.getKey();
                List<Message> messages = entry.getValue();
                if (messages == null || messages.isEmpty()) continue;

                // 检查是否过期（最后一条消息的时间戳）
                Message lastMsg = messages.get(messages.size() - 1);
                if (now - lastMsg.getTimestamp() > EXPIRE_MS) {
                    log.debug("用户 {} 的对话历史已过期，跳过加载", userId);
                    continue;
                }

                Deque<Message> deque = new ArrayDeque<>();
                // 只保留最近 MAX_MESSAGES_PER_USER 条
                int from = Math.max(0, messages.size() - MAX_MESSAGES_PER_USER);
                for (int i = from; i < messages.size(); i++) {
                    deque.addLast(messages.get(i));
                }
                conversations.put(userId, deque);
                totalMessages += deque.size();
            }

            log.info("✅ 对话历史已从磁盘加载: {} 个用户, {} 条消息 (文件: {})",
                    conversations.size(), totalMessages, PERSIST_FILE);

        } catch (Exception e) {
            log.warn("加载对话历史失败 ({}): {}", PERSIST_FILE, e.getMessage());
            // 加载失败不阻止应用启动，使用空历史
        }
    }

    /**
     * 记录用户消息到对话历史
     *
     * @param userId  用户 ID
     * @param role    角色 (user / assistant / system / tool)
     * @param content 消息内容
     */
    public void add(String userId, String role, String content) {
        addMessage(userId, new Message(role, content));
    }

    /**
     * 记录带 tool_calls 的 assistant 消息
     *
     * @param userId   用户 ID
     * @param toolCalls LLM 返回的 tool_calls 列表
     */
    public void addAssistantToolCall(String userId, List<ToolCall> toolCalls) {
        Message msg = new Message("assistant", null);
        msg.setToolCalls(toolCalls);
        addMessage(userId, msg);
    }

    /**
     * 记录工具返回结果消息 (role=tool)
     *
     * @param userId      用户 ID
     * @param toolCallId  工具调用 ID
     * @param result      工具返回结果
     */
    public void addToolResult(String userId, String toolCallId, String result) {
        Message msg = new Message("tool", result);
        msg.setToolCallId(toolCallId);
        addMessage(userId, msg);
    }

    /**
     * 将 Message 对象加入对话历史
     */
    public void addMessage(String userId, Message msg) {
        if (userId == null || userId.isBlank()) return;
        if (msg == null) return;

        Deque<Message> history = conversations.computeIfAbsent(userId,
                k -> new ArrayDeque<>());

        synchronized (history) {
            history.addLast(msg);

            // 超过数量上限，移除最早的
            while (history.size() > MAX_MESSAGES_PER_USER) {
                history.pollFirst();
            }
        }

        // 触发清理检查
        maybeCleanup();

        // 触发持久化（带防抖）
        triggerPersist();
    }

    /**
     * 获取用户最近 N 条对话消息（用于构建 LLM 上下文）
     *
     * @param userId      用户 ID
     * @param maxMessages 最多返回几条消息
     * @return 消息列表（按时间升序，最早的在前面）
     */
    public List<Message> getRecent(String userId, int maxMessages) {
        if (userId == null || userId.isBlank()) return List.of();

        Deque<Message> history = conversations.get(userId);
        if (history == null || history.isEmpty()) return List.of();

        synchronized (history) {
            List<Message> all = new ArrayList<>(history);
            int from = Math.max(0, all.size() - maxMessages);
            return all.subList(from, all.size());
        }
    }

    /**
     * 清除指定用户的对话历史
     */
    public void clear(String userId) {
        if (userId == null) return;
        Deque<Message> removed = conversations.remove(userId);
        if (removed != null) {
            log.debug("清除用户 {} 的对话历史 ({} 条)", userId, removed.size());
            dirtyCount.incrementAndGet();
            persistNow();
        }
    }

    /**
     * 获取当前活跃的对话数量
     */
    public int activeCount() {
        return conversations.size();
    }

    /**
     * 强制立即持久化到磁盘
     */
    public void persistNow() {
        try {
            Path dir = Path.of(System.getProperty("user.home"), ".openilink");
            Files.createDirectories(dir);

            // 构建要持久化的数据
            Map<String, List<Message>> data = new LinkedHashMap<>();
            for (Map.Entry<String, Deque<Message>> entry : conversations.entrySet()) {
                Deque<Message> history = entry.getValue();
                synchronized (history) {
                    if (!history.isEmpty()) {
                        data.put(entry.getKey(), new ArrayList<>(history));
                    }
                }
            }

            String json = objectMapper.writeValueAsString(data);

            try (FileWriter fw = new FileWriter(new File(PERSIST_FILE))) {
                fw.write(json);
            }

            lastPersist = System.currentTimeMillis();
            dirtyCount.set(0);
            log.debug("💾 对话历史已持久化: {} 个用户 (文件: {})", data.size(), PERSIST_FILE);

        } catch (Exception e) {
            log.warn("持久化对话历史失败: {}", e.getMessage());
        }
    }

    // ==================== 内部实现 ====================

    /**
     * 触发持久化（带防抖，避免频繁写盘）
     */
    private void triggerPersist() {
        dirtyCount.incrementAndGet();
        long now = System.currentTimeMillis();

        // 如果距离上次持久化超过防抖间隔，立即写入
        if (now - lastPersist >= PERSIST_DEBOUNCE_MS) {
            persistNow();
        } else {
            // 安排延迟写入（简单的防抖：只要有新数据就推迟）
            // 使用守护线程异步写入，避免阻塞消息处理
            Thread persistThread = new Thread(() -> {
                try {
                    Thread.sleep(PERSIST_DEBOUNCE_MS);
                    if (dirtyCount.get() > 0) {
                        persistNow();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "conv-history-persist");
            persistThread.setDaemon(true);
            persistThread.start();
        }
    }

    /**
     * 定期清理过期对话
     */
    private void maybeCleanup() {
        long now = System.currentTimeMillis();
        if (now - lastCleanup < CLEANUP_INTERVAL_MS) return;

        synchronized (this) {
            if (now - lastCleanup < CLEANUP_INTERVAL_MS) return;
            lastCleanup = now;
        }

        int removed = 0;
        for (Iterator<Map.Entry<String, Deque<Message>>> it = conversations.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Deque<Message>> entry = it.next();
            Deque<Message> history = entry.getValue();
            synchronized (history) {
                if (history.isEmpty() || history.getLast().timestamp < now - EXPIRE_MS) {
                    it.remove();
                    removed++;
                }
            }
        }
        if (removed > 0) {
            log.info("清理了 {} 个过期对话 (当前活跃: {})", removed, conversations.size());
            dirtyCount.incrementAndGet();
            persistNow();
        }
    }

    /**
     * 对话消息（支持 Function Calling）
     */
    public static class Message {
        private String role;
        private String content;
        private long timestamp;

        /** assistant 消息的 tool_calls（Function Calling） */
        private List<ToolCall> toolCalls;

        /** tool 消息的 tool_call_id（Function Calling 结果） */
        private String toolCallId;

        /** 无参构造器（Jackson 反序列化需要） */
        public Message() {}

        Message(String role, String content) {
            this.role = role;
            this.content = content;
            this.timestamp = System.currentTimeMillis();
        }

        public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
        public long getTimestamp() { return timestamp; }
        public void setTimestamp(long timestamp) { this.timestamp = timestamp; }
        public List<ToolCall> getToolCalls() { return toolCalls; }
        public void setToolCalls(List<ToolCall> toolCalls) { this.toolCalls = toolCalls; }
        public String getToolCallId() { return toolCallId; }
        public void setToolCallId(String toolCallId) { this.toolCallId = toolCallId; }
    }

    /**
     * Function Calling 中的工具调用信息
     */
    public static class ToolCall {
        private String id;
        private String type;
        private String functionName;
        private String functionArguments;

        public ToolCall() {}

        public ToolCall(String id, String type, String functionName, String functionArguments) {
            this.id = id;
            this.type = type;
            this.functionName = functionName;
            this.functionArguments = functionArguments;
        }

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public String getFunctionName() { return functionName; }
        public void setFunctionName(String functionName) { this.functionName = functionName; }
        public String getFunctionArguments() { return functionArguments; }
        public void setFunctionArguments(String functionArguments) { this.functionArguments = functionArguments; }
    }
}
