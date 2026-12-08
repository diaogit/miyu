# 密语 / Miyu

[English](README.md) | **简体中文**

自托管的加密聊天工具。一个安卓客户端，一个很小的中继；中继只存密文和公钥。

做它的原因很简单：我想要一个服务器是自己的、密钥不是别人的聊天工具。中继从 2025 年底
起一直跑在家里的一台群晖上。

## 功能

- 一对一聊天走 Signal 协议：PQXDH 建立会话，之后每条消息都用 Double Ratchet 加密。
  私钥一直在手机里。
- 群聊最多 16 人，每个成员有自己的 sender key。群成员变化时所有人的密钥都会轮换，
  被移出的人读不到之后的消息。
- 图片、文件、视频。图片上传前会重编码，先发一张小缩略图，密文按固定尺寸填充。
- 扫二维码加好友。二维码里带对方的身份公钥，所以中继事后换不了；换了第一条消息就会失败。
- 不依赖 Google 服务。扫码用 CameraX + ZXing，收消息用一个前台服务保持一条 SSE 连接，
  去 GMS 的 ROM 也能用。
- 通知默认不显示正文，可以在设置里打开。单聊静音和免打扰时段都在 App 里。
- 别的 App 可以把链接和文件分享进来。

## 中继存了什么

| 会存 | 不会存 |
| --- | --- |
| 密文信封，固定 4096 字节 | 消息内容 |
| 加密后的附件 | 文件密钥、文件名 |
| 每次安装随机生成的设备 ID | 手机号、邮箱、通讯录 |
| 每条消息的发送方 | 群成员名单 |
| 还没被确认收取的消息 | 确认之后的任何副本 |

它仍然能看出谁在和谁聊、什么时候聊、聊得多频繁。任何中继都是这样，剩下的限制写在
[SECURITY.md](SECURITY.md)。

## 目录

```
server/   中继：Node 22，无 npm 依赖，SQLite，SSE
client/   安卓客户端：Kotlin、Compose、libsignal-android
deploy/   部署：Docker、VPS + systemd + Caddy、nginx、Cloudflare Tunnel
```

每个目录都有自己的 README。

## 跑起来

### 中继

```bash
git clone https://github.com/diaogit/miyu.git
cd miyu/server
cp .env.example .env
sudo docker compose up -d --build
curl -s localhost:9999/healthz
```

[Docker 只是其中一种方式](deploy/README.md)。中继就是一个 Node 进程，VPS 上用
systemd + Caddy 完全够用；没有公网 IP 的话也可以挂 Cloudflare Tunnel。不管哪种，
前面都得有 TLS：中继自己只说 HTTP，端口 9999。

### 安卓客户端

```bash
cd miyu/client
export JAVA_HOME=/path/to/jdk17
gradle :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

debug 版不需要配签名就能装。要出正式版，把 `keystore.properties.example` 复制成
`keystore.properties`，填上自己的密钥，再跑 `:app:assembleRelease`。

### 两台手机配对

1. 第一台填服务端地址，点「创建身份并连接」
2. 第一台打开「我的 → 我的二维码」，第二台用「我的 → 添加联系人 → 扫码添加」扫它
3. 想确认中继没法做中间人，核对一次安全码，聊天页右上角的锁形按钮就是

## 附件大小

App 拒绝超过 60 MiB 的文件。这个数字来自 `BuildConfig.MAX_UPLOAD_MB`，存在的理由只有
一个：Cloudflare 不接受超过 100 MB 的代理请求体，而自建大多会把中继挂在隧道后面。

如果中继在 VPS 上、由 Caddy 或 nginx 终止 TLS，就没有这个限制。重新构建时把上限调大，
同时把中继的限制改成一样的：

```bash
gradle :app:assembleRelease -PmaxUploadMb=500
```

```ini
ATTACHMENT_MAX_BYTES=524288000
```

上传是边收边写盘的，卡你的不是内存，是磁盘空间和上行带宽。附件不分片，传断了要整块
重来。

## 两点值得知道

**中继可以做中间人。** 在你核对安全码之前，一个恶意的中继可以把两台手机的密钥都换成自己
的。扫码邀请会在扫码那一刻固定公钥，安全码可以事后确认。两样都不做，就等于完全信任
跑服务端的人。这类协议都是这个性质，Signal 也一样。

**后台收消息靠一个前台服务撑着。** 这里没有推送服务，是故意的：不用 Google，也不用第三方。
手机省电策略把服务杀掉的话，消息要等你下次打开 App 才到；长时间息屏进 Doze 也是同样。

## 状态

能用，但还早。我在一台真机加一个模拟器上，对着 NAS 上的中继测过：注册、PQXDH 握手、
附件、群成员变更、扫码邀请、资料同步、系统分享、后台接收。
具体哪些测过、哪些没测过，[client/README.md](client/README.md) 里列着。

欢迎提 issue 和 PR。

## 许可证

AGPL-3.0。客户端链接了 libsignal，它是 AGPL-3.0，所以整体也必须是。实际含义：如果你改了
中继并给别人提供服务，需要把改后的源码给使用者。详见 [LICENSE](LICENSE)。
