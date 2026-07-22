package com.example.wechatbot.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.List;

/**
 * iLink Bot 消息事件模型
 * <p>
 * 映射 getUpdates 长轮询返回的消息结构。
 * 参考 iLink 协议中 msgs[] 的结构。
 */
@Data
public class MessageEvent {

    /** 消息全局 ID */
    @JsonProperty("msg_id")
    private String msgId;

    /** 发送方用户 ID（如 user@im.wechat） */
    @JsonProperty("from_user_id")
    private String fromUserId;

    /** 接收方用户 ID（Bot 自身 ID） */
    @JsonProperty("to_user_id")
    private String toUserId;

    /** 消息类型 1=文本, 2=图片, 3=语音, 4=视频, 5=文件 */
    @JsonProperty("message_type")
    private int messageType;

    /** 上下文 Token（回复时必须原样回传） */
    @JsonProperty("context_token")
    private String contextToken;

    /** 客户端 ID */
    @JsonProperty("client_id")
    private String clientId;

    /** 消息项列表 */
    @JsonProperty("item_list")
    private List<MessageItem> itemList;

    /** 提取文本内容 */
    public String getTextContent() {
        if (itemList == null || itemList.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (MessageItem item : itemList) {
            if (item.getType() == 1 && item.getTextItem() != null) { // TYPE_TEXT = 1
                String text = item.getTextItem().getText();
                if (text != null) {
                    sb.append(text);
                }
            }
        }
        return sb.toString();
    }

    @Data
    public static class MessageItem {

        /** 消息项类型 1=文本, 2=图片, 3=@提及 */
        private int type;

        @JsonProperty("text_item")
        private TextItem textItem;
    }

    @Data
    public static class TextItem {

        /** 文本内容 */
        private String text;
    }
}
