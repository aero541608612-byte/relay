> 归档：这是 v0.2.0 时期的设计/测试笔记。**本项目整体免责声明见根目录 `DISCLAIMER.md`。**当前版本已增加群聊、图片/文件、启动锁/应急密码、定时清理等功能；部分细节（版本号、默认中继、包体积、构建方式）已过时，以仓库根目录 README 为准。

# LCS — 端到端加密即时通信（自建 App）

零服务器、零运维的 Android 加密聊天客户端。密码学全部使用 Signal 官方
的 libsignal 实现（X3DH/PQXDH + Double Ratchet），传输走公共 ntfy 中继。

---

## 一、它解决了 Nullspace Lite 的哪些问题

| 问题（Nullspace Lite） | 本 App 的做法 |
|---|---|
| topic = SHA-256(房间密码)[0..8]，可字典爆破、可全网订阅 | 每设备 128 bit 随机 mailbox，topic 不可枚举 |
| 房间密码派生的共享 AES 密钥，无前向保密 | X3DH 协商 + Double Ratchet，每条消息独立密钥，有 FS/PCS |
| 所有成员共享一把密钥，无法追溯泄露源 | 每设备独立身份密钥对，泄漏可定位到设备 |
| 私聊用静态 ECDH，无前向保密 | 每设备长期身份 + 每次会话棘轮 |
| 手写 P-256 点运算与 ECDSA | 不写任何密码学原语，全部调用 libsignal |
| 本地密钥由 android_id 派生 | AndroidKeyStore 生成不可导出的 AES-256-GCM 密钥 |

---

## 二、五个要求的实现

### 1. 消息收发正常

`Repo.sendText()` → `SessionCipher.encrypt()` → 发布到对端 mailbox topic。
接收方 `SessionCipher.decrypt()` → 落库 → 回 ACK。

会话建立：`Identity.bundleJson()` 发布目录 → 对端 `fetchBundle()` →
`SessionBuilder.process(PreKeyBundle)` 完成 X3DH。

### 2. 长离线后上线能拉历史

三层机制叠加：

1. **中继缓存补拉**：ntfy 的 `Cache: yes` + 订阅时 `?since=<lastId>`，
   覆盖中继缓存窗口（ntfy.sh 免费档约 12 小时）内的全部消息。
2. **发送方补发**：发出的消息落库为 `state=1`（已发未确认），
   收到对端 ACK 才置 `state=2`。`resendPending()` 在每次上线和每 5 分钟
   重投所有未确认消息，因此对端离线再久，只要发送方上线一次就能补齐。
3. **ACK 驱动**：接收方每收到新消息就回 `{"k":"a","q":<upto>}`，
   让发送方精确知道投递边界，避免无限重发。

> 语义：保证"最终送达"。若双方都长期离线且发送方从未再次上线，
> 中继缓存过期后该条消息只能等发送方下次上线补发。

### 3. 本地全加密、无明文

`FieldCrypto` 用 AndroidKeyStore 里的 AES-256-GCM 密钥对每个字段单独加密，
落库格式为 `[12B IV][密文+Tag]`。

加密覆盖：身份密钥、会话棘轮状态、预密钥、联系人（名字/公钥/信箱/序号）、
消息正文、密文、时间戳、中继游标。

库中仅剩的明文是自增主键、方向位、投递状态位——这些是协议控制量，
不承载任何用户内容。即使整个 `/data/data` 被拷走，没有该设备的
Keystore 也无法解密。

### 4. ntfy 429 处理

`NtfyClient` 做了四层：

1. **本地令牌桶**：每实例 2 条/秒、突发 10 条，先自我节流；
2. **响应解析**：读 `Retry-After` 与 `X-RateLimit-Reset`，按服务端指示等待；
3. **指数退避 + 抖动**：1.5s 起翻倍，上限 90s，加 1/3 随机抖动防同步风暴；
4. **实例冷却与轮换**：被限流的实例冷却 45s，自动切到 `ntfy.envs.net`。

订阅侧同样处理，且断线重连始终带 `since=<最后 id>`，不会漏消息。

### 5. 不自建 VPS

全部走公共中继：`ntfy.sh` 与 `ntfy.envs.net` 双实例冗余。
项目里没有任何服务端代码，也没有需要部署的组件。

---

## 三、协议细节

```
身份：Curve25519 身份密钥对 + Ed25519 签名（libsignal 内部）
注册：registrationId + deviceId(=1) + mailbox(128bit 随机)

目录（可枚举，只含公钥）:
  topic = "lcs-dir-" + hex(SHA256("dir|" + IK_pub))[0..16]
  payload = { ik, rid, dev, spkId, spk, spkSig, kybId, kybPk, kybSig, opk[], mb }

消息（不可枚举）:
  topic = "lcs-msg-" + mailbox
  payload = { v, k:"m", f:<senderTag>, i:<uid 仅首次>, q:<seq>, t:<ctType>, c:<b64>, m:<mid> }

ACK:
  payload = { v, k:"a", f:<senderTag>, q:<已收到的最大 seq> }

senderTag = hex(SHA256("st|" + uid))[0..12]
```

首次通信时信封带 `i`（发送者身份公钥），用于对端建档；之后省略，
降低元数据暴露。

---

## 四、已知限制

1. **元数据**：中继仍能看到"某 mailbox 在何时有流量、报文多大"。
   消息内容、发送者身份、时间戳都在密文内。
2. **首次信任（TOFU）**：首次见到对端公钥即信任。若要防中间人，
   需线下比对身份指纹（界面已显示 uid 前缀，完整指纹待加二维码比对）。
3. **文本长度**：单条 1800 字符（ntfy 免费档单条 4096 字节限制）。
4. **群聊**：未实现（`SenderKeyStore` 已就绪，可直接接 Sender Key）。
5. **多设备**：v0.1 单设备。
6. **APK 体积**：73 MB，主要是 libsignal 的 arm64 native 库（74 MB）。

---

## 五、构建

```bash
# 环境：JDK 17+、Android SDK 34
# 注意：本机为 arm64，需用系统 aapt2（已写入 gradle.properties）

gradle assembleDebug
# 输出：app/build/outputs/apk/debug/app-debug.apk

# 生成第二个独立包（用于同机双端互通自检）
gradle assembleDebug -PappId=dev.lcs.msg.probe
```

`gradle.properties` 里的关键项：

```properties
android.aapt2FromMavenOverride=/usr/lib/android-sdk/build-tools/debian/aapt2
```

Google 官方 build-tools 只提供 x86_64 版 aapt2，在 arm64 主机上必须覆盖为
系统原生 aapt2，否则 `Aapt2 Daemon startup failed`。

---

## 六、使用

1. 两台设备各装一个包，打开 App。
2. 首页「我的邀请串」→ 复制。
3. 对方「添加联系人」粘贴邀请串 → 添加。
4. 进入会话发第一条消息。首条会走 PreKey 消息完成 X3DH。
5. 之后每条消息状态依次为：待发送 → 已发送·未确认 → 已送达。

---

## 七、自检（开发用）

同时安装 `dev.lcs.msg` 与 `dev.lcs.msg.probe`，两者会通过固定 topic
`lcs-pair-a` / `lcs-pair-b` 自动交换邀请串、建立会话、互发消息。
结果只输出到 logcat：

```bash
adb logcat -s LCSTEST
```

---

## 八、实机验证结果

在本机（arm64 Android）同时安装 `dev.lcs.msg` 与 `dev.lcs.msg.probe` 两个包，
通过固定配对 topic 自动互相发现并收发，logcat 实测：

| 验证项 | 结果 |
|---|---|
| X3DH 会话建立 | 通过（首条 PreKey 消息解密成功） |
| 双向收发 | 通过（两端各 12 条，收/发交错） |
| 投递状态机 | 通过（0 待发 → 1 已发未确认 → 2 已送达） |
| ACK 回执 | 通过（对端收到后本地转 2） |
| 长离线补拉 | 通过（重启后拉回缓存窗口内的历史消息） |
| 重复去重 | 通过（多实例/补发重复投递被 DuplicateMessageException 拦下） |
| 429 处理 | 通过（观察到退避、实例冷却与自动恢复） |
| 本地零明文 | 通过（对导出库全表全列 + 原始字节 grep 校验，无命中） |

### 测试过程中修掉的真实缺陷

1. **目录条目超限**：Kyber1024 公钥本身约 2 KB，加上 50 个一次性预密钥
   后超出 ntfy 单条 4096 B 上限，发布被静默拒绝 → 预密钥降到 8 个。
2. **信箱未回填**：对端先收到消息时会自动建档，但那时还不知道对方信箱，
   该字段为空；随后按邀请串添加时直接复用了这条旧记录，导致回复发到空 topic。
   → 添加联系人时强制用邀请串里的信箱回填。
3. **中继游标指向空洞**：持久化的 `since` id 过期后，poll 与订阅都从
   不存在的位置起步，表现为"订阅成功但永远收不到"。
   → 改为从缓存起点全量拉取，用重复检测去重。
4. **SQLite 空闲页明文残留**：`UPDATE`/`DELETE` 只标记页空闲，旧字节仍留在文件里，
   早期版本还把对端公钥明文写进了主键。→ 开启 `PRAGMA secure_delete`、
   启动时 `VACUUM` 压实、主键改为 SHA-256 摘要、并迁移清理旧格式行。

### 当前落盘结构

```
明文列：rowid / 方向 / 投递状态（纯控制位，无用户数据）
密文列：身份密钥、预密钥、会话棘轮、联系人全部字段、消息正文与密文、时间戳、中继游标
主键列：对端身份以 SHA-256 摘要出现，无法还原"和谁通过信"
```


---

## 九、v0.2.0 加固（本轮）

### 1. 会话安全码（防中间人）

会话页右上角「安全码」→ 显示 60 位数字（12 组，3 组一行）。
算法：`SHA-512("lcs-sn|" + 较小公钥 + 较大公钥)` 取前 48 字节映射为 12 个 5 位组。

- 双方算出的序列**必然相同**；
- 中间人插入自己的公钥后，两侧序列**必然不同**；
- 必须在**另一个可信渠道**（当面、电话、其他已认证的通信）逐组比对，不要在同一通道里发。
- 确认后状态记为本机「已确认 ✓」，未确认时标题显示红色「安全码未核对」。

### 2. 发布构建与防重打包

- 正式 keystore：`lcs-release.jks`（RSA 4096，有效期 10000 天）
- 证书 SHA-256：`7E:E0:B4:32:...:7E:00`，已硬编码进 `Integrity.check()`
- 启动时校验自身签名证书摘要，不匹配直接弹窗退出
- R8 代码收缩 + 资源收缩，dex 从 5.2 MB 压到 0.96 MB
- SelfTest 仅在 `BuildConfig.DEBUG` 下运行，release 包不会自检发消息

### 3. 信封去掉发送者身份

原先首次消息会在信封里带 `i`（发送者身份公钥），用于对端自动建档。
现在**完全移除**：信封只含 `f`（发送者标签 = SHA-256 派生）与密文。

- 中继无法从信封得知发送者是谁；
- 代价：**必须先双向上交换邀请串**，未建档的来信会被直接丢弃（日志 `未知标签`）。

### 4. 体积

| 阶段 | 大小 | 说明 |
|---|---|---|
| 初始 debug | 73 MB | 混入 41 MB 的 macOS/Windows 桌面 native 库 |
| 剔除桌面库 | 32 MB | debug + 12 MB zipalign 填充 |
| **release 正式包** | **16.3 MB** | R8 收缩 + 原生库压缩，无填充 |

---

## 十、安装说明（重要）

`v0.2.0` 使用**正式证书**签名，与之前的 debug 包签名不同，
无法覆盖安装。设备上若已有 debug 版，需先卸载再安装本包。
