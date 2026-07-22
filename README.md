# 微信 ClawBot Spring Boot Demo

基于 **OpenILink Java SDK** (`com.openilink:openilink-sdk-java`) + **Spring Boot 3.2** 的微信个人号 Bot 示例项目。

## 功能

- ✅ 通过 iLink 协议接入微信个人号 Bot（clawbot）
- ✅ 长轮询接收用户消息
- ✅ **控制台实时打印消息**（发送方 + 消息内容 + 时间）
- ✅ **自动回复固定内容**
- ✅ REST 接口管理 Bot（状态查询、健康检查、重启）
- ✅ 断线重连、异常退避、会话过期自动恢复

## 架构

```
微信客户端 ←→ iLink 服务器 (ilinkai.weixin.qq.com)
                    ↕ HTTP 长轮询
              Spring Boot Bot 服务
                    ↕
              控制台输出 + 自动回复
```

### iLink 协议 5 个核心接口

| 接口 | 路径 | 用途 |
|------|------|------|
| getUpdates | `POST /ilink/bot/getupdates` | 长轮询接收消息（35s hold） |
| sendMessage | `POST /ilink/bot/sendmessage` | 发送消息 |
| getUploadUrl | `POST /ilink/bot/getuploadurl` | 获取媒体上传地址 |
| getConfig | `POST /ilink/bot/getconfig` | 获取 Bot 配置 |
| sendTyping | `POST /ilink/bot/sendtyping` | 发送"正在输入…"状态 |

## 项目结构

```
wechat-bot-demo/
├── pom.xml
├── README.md
└── src/main/
    ├── java/com/example/wechatbot/
    │   ├── WechatBotApplication.java      # 启动类
    │   ├── config/
    │   │   ├── OpenILinkProperties.java    # SDK 配置属性
    │   │   ├── BotProperties.java          # 自动回复配置
    │   │   └── OpenILinkConfig.java        # SDK 客户端配置（待启用）
    │   ├── model/
    │   │   ├── MessageEvent.java           # 消息事件模型
    │   │   └── BotStatus.java              # Bot 状态模型
    │   ├── service/
    │   │   ├── BotService.java             # 核心：长轮询 + 控制台打印 + 自动回复
    │   │   └── IlinkHttpClient.java        # iLink HTTP 协议客户端
    │   └── controller/
    │       └── BotController.java          # REST 管理接口
    └── resources/
        └── application.yml                 # 应用配置
```

## 快速开始

### 1. 获取 Bot Token

微信 clawbot 需要通过 iLink 协议扫码登录获取 `bot_token`：

```
POST https://ilinkai.weixin.qq.com/ilink/bot/get_bot_qrcode?bot_type=3
  → 获取二维码（用草料等工具解码为图片）

POST https://ilinkai.weixin.qq.com/ilink/bot/get_qrcode_status
  → 轮询扫码状态 (wait → scaned → confirmed)
  → 返回 bot_token 和 ilink_bot_id
```

> 💡 也可以使用 OpenILink Hub (`openilink-hub`) 来管理扫码和 Token 分发。

### 2. 配置 Bot Token

编辑 `src/main/resources/application.yml`：

```yaml
openilink:
  enabled: true
  bot-token: "你的bot_token"   # 扫码登录后获取
  ilink-bot-id: "你的bot_id"   # 扫码登录后获取

bot:
  reply-text: "你好！我已收到你的消息。"  # 自定义自动回复内容
  log-message-to-console: true            # 控制台打印消息
  send-typing: true                       # 发送"正在输入…"状态
```

或通过环境变量：

```bash
export BOT_TOKEN="你的bot_token"
export ILINK_BOT_ID="你的bot_id"
```

> 💡 **最简单的方式**：第一次启动时 token 为空，项目会自动提示你访问扫码页面。

### 3. 启动项目

```bash
# 编译运行
mvn clean package
java -jar target/wechat-bot-demo-1.0.0.jar

# 或直接
mvn spring-boot:run
```

### 4. 获取二维码

**方式 A：浏览器扫码（推荐）**

启动项目后，打开浏览器访问：

```
http://localhost:8080/api/bot/login/qrcode
```

返回 JSON：
```json
{
  "qrcode": "qrc_8f4b7b1d...",
  "qrImgUrl": "https://weixin.qq.com/x/AbCdEfGhIj",
  "status": "wait",
  "message": "请使用微信扫描二维码"
}
```

然后访问扫码页面（含二维码图片 + 实时状态）：
```
http://localhost:8080/api/bot/login/page?qrcode=qrc_8f4b7b1d...
```

用 **微信** 扫描页面中的二维码 → 手机确认 → 页面自动显示 `bot_token`。

**方式 B：命令行 curl**

```bash
# 1. 获取二维码
curl -X POST http://localhost:8080/api/bot/login/qrcode

# 返回: {"qrcode":"qrc_xxx", "qrImgUrl":"https://weixin.qq.com/x/xxx", ...}

# 2. 把 qrImgUrl 生成二维码图片（用草料等工具），用微信扫描

# 3. 轮询扫码状态（每 2 秒一次）
curl "http://localhost:8080/api/bot/login/status?qrcode=qrc_xxx"

# 状态: wait → scaned → confirmed
# confirmed 时返回 bot_token + ilink_bot_id
```

**方式 C：直接用 curl 调微信接口**

```bash
# 获取二维码
curl 'https://ilinkai.weixin.qq.com/ilink/bot/get_bot_qrcode?bot_type=3'

# 轮询状态
curl 'https://ilinkai.weixin.qq.com/ilink/bot/get_qrcode_status?qrcode=XXXXX' \
  -H 'iLink-App-ClientVersion: 1'
```

### 5. 凭证自动保存

扫码成功后，凭证会自动保存到 `~/.openilink/credentials.json`：

```json
{
  "bot_token": "ilinkbot_xxxxx",
  "ilink_bot_id": "xxx@im.bot",
  "ilink_user_id": "xxx@im.wechat",
  "baseurl": "https://ilinkai.weixin.qq.com"
}
```

下次启动时会自动加载，无需重复配置。

### 6. 查看效果

启动后控制台输出：

```
==================== Bot 启动 ====================
Base URL : https://ilinkai.weixin.qq.com
Bot Token: your_****oken
轮询超时 : 35000ms
================================================
长轮询循环已启动, cursor: (初始)

╔══════════════════════════════════════════════════╗
║  📩 收到微信消息                                    ║
╠══════════════════════════════════════════════════╣
║  发送方    : user123@im.wechat                     ║
║  消息内容  : 你好                                   ║
║  接收时间  : 2026-07-16T10:30:00                   ║
║  游标位置  : abc123def...                           ║
╚══════════════════════════════════════════════════╝

  ✅ 已自动回复 → user123@im.wechat
  回复内容: 你好！我已收到你的消息。
```

### 5. 管理接口

```bash
# 查看 Bot 状态
curl http://localhost:8080/api/bot/status

# 健康检查
curl http://localhost:8080/api/bot/health

# 重启 Bot
curl -X POST http://localhost:8080/api/bot/restart
```

## Maven 依赖说明

当前使用的 OpenILink Java SDK：

```xml
<dependency>
    <groupId>com.openilink</groupId>
    <artifactId>openilink-sdk-java</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>
```

⚠️ **SNAPSHOT 版本**可能需要配置私有 Maven 仓库。如果需要，在 `~/.m2/settings.xml` 中添加：

```xml
<profiles>
    <profile>
        <id>openilink</id>
        <repositories>
            <repository>
                <id>openilink-snapshots</id>
                <url>https://repo.openilink.com/repository/maven-snapshots/</url>
                <snapshots><enabled>true</enabled></snapshots>
            </repository>
        </repositories>
    </profile>
</profiles>
<activeProfiles>
    <activeProfile>openilink</activeProfile>
</activeProfiles>
```

> 具体仓库地址请参考 [openilink.com](https://openilink.com) 官方文档。

## 两种实现方式

当前项目提供了两种消息处理方式：

### 方式一：OpenILink SDK 高级 API（推荐，待 SDK 完善后启用）

```java
OpenILinkClient client = OpenILinkClient.builder()
        .baseUrl("https://ilinkai.weixin.qq.com")
        .botToken("your-token")
        .build();

client.onMessage(event -> {
    System.out.println("收到: " + event.getTextContent());
    event.reply("固定回复内容");
});

client.start();  // 启动长轮询
```

参见 `config/OpenILinkConfig.java` 中的注释代码。

### 方式二：iLink HTTP 协议直接调用（当前使用）

直接调用 iLink 5 个 HTTP 接口，参见 `service/IlinkHttpClient.java` 和 `service/BotService.java`。

## 参考资料

- [OpenILink 官网](https://openilink.com)
- [openilink-sdk-java GitHub](https://github.com/openilink/openilink-sdk-java)
- [OpenILink V2EX 社区](https://global.v2ex.co/t/1200153)
- [iLink 协议分析](https://github.com/hao-ji-xing/openclaw-weixin/blob/main/weixin-bot-api.md)
- [WxJava — 微信公众号 Java SDK](https://github.com/binarywang/WxJava)（公众号/小程序场景备用方案）
