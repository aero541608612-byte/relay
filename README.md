# Relay

**Relay**（协议标识仍是 `LCS1`）是一个 Android 端的端到端加密即时通信客户端：

- 无账号、无手机号、无自建服务器；
- 使用 Signal 官方的 **libsignal**（X3DH/PQXDH + Double Ratchet）；
- 消息经公共 ntfy 实例传输，MQTT 作为备用实时通道；图片/文件加密后走 ntfy 附件；
- Compose Material 3 界面，支持联系人、群聊、定时清理、启动锁与应急清理。

> 状态：**实验性 / alpha**，未经过第三方安全审计。
> 不是匿名工具：公共中继能看到连接 IP、主题、消息时间与大小等元数据；它保护的是消息内容。
>
> **仅限学习使用，请于24小时内删除。** 本仓库用于学习、研究与技术交流，不得用于任何非法用途。详情见 [DISCLAIMER.md](DISCLAIMER.md)。


当前 App 版本：**0.20.7**（`dev.lcs.msg`，Android 8.0+，arm64-v8a）。

预编译包：[`dist/Relay-0.20.7.apk`](dist/Relay-0.20.7.apk)（release 签名；校验和见 `dist/SHA256SUMS`）。

## 功能

- **身份与邀请**：设备本地生成 Curve25519/Ed25519 身份与一次性预密钥；用 `LCS1:` 邀请串或二维码添加联系人；支持一次性邀请码。
- **端到端加密**：libsignal 的 X3DH/PQXDH 会话建立 + Double Ratchet；会话安全码用于线下核对（防中间人，TOFU）。
- **消息**：文本、图片与文件；投递状态（待发/已发未确认/已送达）；离线缓存补拉、ACK、自动重发、2 秒重复发送抑制。
- **群聊**：创建群、群邀请与入群审批、群成员/群主转让、群头像、群文件；群消息按成员逐个双人会话扇出（不使用 SenderKey）。
- **定时清理**：按联系人设置 60 秒定时清理；一次性邀请码兑换后自动开启。
- **启动锁**：本地密码（PBKDF2）保护主密钥；错误次数冷却；支持**应急密码 → 重置本地数据**。
- **本地加密**：AndroidKeyStore AES-256-GCM 字段级加密；`secure_delete` + 启动 VACUUM；锁屏/清理路径。
- **传输**：默认 ntfy 实例，失败时回退；公共 MQTT（EMQX/HiveMQ）作为备用实时通道；ntfy 附件通道。
- **其他**：通知、前台服务、开机恢复、二维码扫描、诊断日志导出、DEBUG 自检/双包 probe。

## 安全模型与已知限制

- **无服务器**：没有应用后端；ntfy/MQTT 是第三方公共基础设施。它们可以看到 IP、topic（随机 mailbox 或由身份派生的目录 topic）、连接时间、消息大小、频率；看不到消息内容。
- **元数据**：目录 topic 可由身份公钥推导，因此目录条目可被枚举（只含公钥/预密钥）；消息 topic 是 128-bit 随机 mailbox。附件 URL 可被持有者访问，但内容是加密的。
- **TOFU**：首次信任对方身份；请通过安全码线下核对。签名校验/证书固定不替代安全码核对。
- **群聊**：逐成员扇出，因此成员越多发送消息数越多、元数据越多；没有 SenderKey，也没有多设备。
- **离线/存储**：ntfy 免费缓存窗口有限（消息约 12 小时、附件约 3 小时）；发送方离线太久时可能未能补发早期消息。公共 MQTT 不保证持久化。
- **构建真实性**：RELEASE 包会校验签名证书（`Integrity.kt`）；DEBUG 跳过。用你自己的 release 签名构建时需要修改 `EXPECTED` 或仅在 DEBUG 下运行。
- **签名**：正式构建的签名密钥与密码不提交到仓库；`keystore.properties` 被 `.gitignore` 排除。请使用你自己的密钥。仓库中的 `dist/Relay-0.20.7.apk` 是为了方便安装而附带的官方签名构建。
- **无匿名性**：不防流量分析；不隐藏 IP（对中继/服务器）；不要把它当作 Tor。
- **未审计**：libsignal 是成熟库，但本 App 自身的协议编排、锁屏、清理等代码没有第三方审计。
- **依赖许可**：libsignal 是 AGPL-3.0，因此本项目采用 AGPL-3.0；见 `LICENSE` 与 `THIRD_PARTY_NOTICES.md`。
- **体积**：release APK 约 16–17 MB，主要是 libsignal native 库；仅 `arm64-v8a`。

更早版本（v0.2.0）的详细设计笔记保留在 [`docs/legacy-notes.md`](docs/legacy-notes.md)，其中一些细节已过时。

## 构建

要求：JDK 17+、Android SDK 34（platform + build-tools）。

```sh
./gradlew assembleDebug --console=plain
# 输出 app/build/outputs/apk/debug/app-debug.apk

# 同机双端自检包（package dev.lcs.msg.probe）
./gradlew assembleDebug -PappId=dev.lcs.msg.probe --console=plain
```

Release（可选，需要自己的 keystore）：

```sh
cp keystore.properties.sample keystore.properties
# 编辑 keystore.properties（该文件不会提交）
./gradlew assembleRelease --console=plain
```

- `keystore.properties` 是 git-ignored 文件，不要提交；使用 `keystore.properties.sample` 作为模板。
- 如果使用自己的签名密钥，请同时更新 `app/src/main/java/dev/lcs/msg/crypto/Integrity.kt` 中的证书 SHA-256（或仅在 debug 下构建）。
- 在 ARM64 主机上如遇 aapt2 未正常执行，请在用户级 `~/.gradle/gradle.properties` 配置 `android.aapt2FromMavenOverride`，不要写进项目配置。
- `gradle.properties` 的 `org.gradle.jvmargs=-Xmx3g` 适用于本地构建；CI 也使用 Gradle Wrapper。

## 仓库结构

```
app/                     Android App 源码
docs/legacy-notes.md     早期设计/测试笔记（归档）
keystore.properties.sample
THIRD_PARTY_NOTICES.md
LICENSE                  AGPL-3.0
```

## 免责声明

完整内容见 [DISCLAIMER.md](DISCLAIMER.md)。本项目按“现状”提供，不作任何担保；仅限学习使用，请于24小时内删除。

## 许可

本项目以 **AGPL-3.0** 授权。使用 `org.signal:libsignal-android`（AGPL-3.0）是采用该许可的原因之一。详见 [`LICENSE`](LICENSE) 与 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)。

本项目不是 Signal、Tor、ntfy、Eclipse Paho 或 ZXing 的官方项目。
