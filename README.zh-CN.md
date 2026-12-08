# 密语 / Miyu

[English](README.md) · **简体中文**

自托管的端到端加密聊天工具：一个 Android 客户端，一个只存密文的中继服务。

没有手机号、没有邮箱、没有账号。身份就是设备上生成的一对密钥，服务端除了一个
随机设备 ID 之外什么都不知道。

- **一对一**：Signal 协议（PQXDH 建立会话 + Double Ratchet 加密每条消息），
  前向保密和事后恢复都是真的，不是宣传词。
- **群聊**：基于 Signal sender key，最多 16 人；成员变更会提升 epoch 并轮换所有人
  的群密钥，被移出的人读不到之后的消息。
- **图片/文件/视频**：默认上限 60 MB（见下文，可自行调大）；图片发送前重编码
  （23 MB 照片会变成约 40 KB），缩略图先行，密文按统一尺寸填充，中继分不出你发的
  是表情还是视频。
- **扫码加好友**：邀请码里带对方的身份公钥，扫码即完成身份固定。
- **不依赖 Google**：扫码用 CameraX + ZXing，收发用前台服务保持一条 SSE 连接，
  去 GMS 的 ROM 也能用。
- **不打扰**：通知默认不含正文；免打扰支持单会话静音和夜间时段；不用唤醒锁和闹钟。

服务端**知道**：密文、随机设备 ID、消息的收发方、未读消息（直到确认）。
服务端**不知道**：消息内容、文件密钥、手机号、通讯录、群成员。
它仍能推断"谁和谁、什么时候、多频繁"——这是任何中继的固有属性，写在
[`SECURITY.md`](SECURITY.md) 里而不是藏着。

## 目录结构

```
server/   中继：Node 22，零 npm 依赖，SSE，SQLite
client/   安卓客户端：Kotlin、Compose、libsignal-android
deploy/   部署方案：Docker、VPS + systemd、nginx、Cloudflare Tunnel
```

## 快速开始

### 1. 跑一个中继

```bash
git clone https://github.com/diaogit/miyu.git
cd miyu/server
cp .env.example .env
sudo docker compose up -d --build
curl -s localhost:9999/healthz      # {"ok":true,...}
```

没有 Docker 也可以，三种部署方式见 [`deploy/README.md`](deploy/README.md)：

- **公网 VPS + systemd + Caddy**（不用 Docker，Caddy 自动申请证书）
- **VPS + nginx**（已有 nginx 的话）
- **Cloudflare Tunnel**（没有公网 IP / 不开放端口）

无论哪种，前面都要有 TLS：中继本身只说 HTTP，端口 9999。

#### 关于那个 60 MB 的附件上限

它**不是协议限制**，也**不是你自己部署时的硬限制**。这条链是这样的：

| 层 | 默认值 | 来源 |
|---|---|---|
| 客户端 | 60 MiB | `BuildConfig.MAX_UPLOAD_MB`，为的是单个上传不撞破 Cloudflare 的 100 MB 单请求上限 |
| 中继 | 64 MiB | `.env.example` 里的 `ATTACHMENT_MAX_BYTES` |
| Cloudflare | 单请求 100 MB | **只有**当中继挂在 Cloudflare Tunnel 后面时才有 |

**Cloudflare 的上限只在你把 Cloudflare 放在前面时才成立。** 如果是公网 VPS 自己用
Caddy 或 nginx 终止 TLS，根本没有这层代理限制，把两个数字调大再重新构建即可：

```bash
# 客户端
gradle :app:assembleRelease -PmaxUploadMb=500      # 500 MiB
# 中继
ATTACHMENT_MAX_BYTES=524288000
```

上传是**流式落盘**的，不会整包进内存，所以中继的内存不是瓶颈；真正的限制只有磁盘
空间和你的上行带宽。存储的 blob 是密文（明文 + 16 字节 GCM tag）向上取整到 64 KiB
的倍数；附件不做分片，所以中断的传输要整块重来。

### 2. 构建客户端

```bash
cd miyu/client
export JAVA_HOME=/path/to/jdk17
gradle :app:assembleDebug          # 可直接安装，无需配置签名
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

要出正式版：把 `keystore.properties.example` 复制成 `keystore.properties`，
填上自己的密钥，然后 `:app:assembleRelease`。

### 3. 两台手机配对

1. 第一台填服务端地址 → **创建身份并连接**
2. **我的 → 我的二维码**，另一台 **我的 → 添加联系人 → 扫码添加**
3. 想确认中继没法做中间人，就核对一次**安全码**（聊天页右上角 🔒）

## 两个必须理解的限制

1. **不核对安全码的话，中继理论上可以替换身份公钥**。扫码邀请在扫码那一刻固定了
   公钥，之后核对安全码可以再确认一次。所有基于这套协议的软件都是这样。
2. **后台收消息依赖前台服务存活**。项目刻意不接推送服务（不碰 Google、不碰第三方），
   因此激进的省电策略仍可能杀掉它；Android Doze 期间消息会在唤醒后到达。

完整威胁模型和已知限制见 [`SECURITY.md`](SECURITY.md)。

## 许可证

**AGPL-3.0**。客户端链接了 `libsignal`（AGPL-3.0），因此整体必须同样以 AGPL 发布。
实际含义：如果你修改了中继并对外提供服务，你需要向使用者提供修改后的源码。
详见 [`LICENSE`](LICENSE)。
