# LedgerCapture Android (GPL-3.0)

极简无损、零分类规则、零 Tailscale 依赖的 Android 原始交易事件采集 LSPosed 模块，以 `git submodule` 零魔改复用上游 [`AutoAccountingOrg/AutoAccounting`](https://github.com/AutoAccountingOrg/AutoAccounting) 的 Hook 能力，将 100% 原始载荷经 **X25519 + HKDF-SHA256 + GZIP + AES-256-GCM + Bearer + HMAC-SHA256** 端到端加密后通过公网 CDN（ESA / EdgeOne）可靠上报至个人账本服务端。

## 架构特点

1. **零 Patch 上游 Submodule 复用 (`vendor/AutoAccounting`)**
   - `settings.gradle.kts` 直接引入上游 `:dex`（`vendor/AutoAccounting/dex`，提供 `dexlib2` 混淆类动态扫描）。
   - `:upstream-hooks` 模块在编译期通过 Gradle `Sync` 任务直接组合上游的 5 类无损采集代码（`core`、`android`、`sms`、`wechat`、`alipay`）与精简常量，仅在模块侧替换 `XposedModule`、`AnalysisUtils`（零关键字过滤）、`JsAPI`（跨进程原始采集桥）、`SettingAPI`、`LogAPI`、`CommonHooker`，**对 `vendor/AutoAccounting` 保持 0 Patch**。
   - **完全剥离**上游 QuickJS 规则引擎、本地 Ktor/Netty 服务器、分类/拆单规则与 PaddleOCR，APK 体积精简、稳定可靠。
2. **手机端 100% 无损原始采集 + 离线出队队列**
   - 捕获微信 WCDB / 转账 / 红包 / 网页、支付宝 SyncMessage / MessageBox / WebView、系统通知、短信的原始载荷，计算规范 SHA-256 `event_hash`，落本地 Room SQLite（`pending_raw_events`）。
   - 未确认送达的事件永不自动清理；已确认事件按可配置天数（默认 7 天）本地保留以便只读查看排错。
3. **内置订单页原始 UI 树 + 截屏抓手**
   - 系统下拉快捷磁贴「**抓取订单页**」（`OrderCaptureTileService`）：一键抓取当前淘宝 / 京东 / 美团 / 拼多多 / 饿了么 / 抖音等订单详情页的完整无损 UI 树 JSON（`source="ui_tree"`），并可选附带压缩至 `≤ 400 KB` 的 WebP 截屏（`source="screenshot"`）。
   - 优先使用按需触发的 `OrderAccessibilityService`，未开启无障碍时自动回退至 Root（`su -c uiautomator dump /dev/tty` + `su -c screencap -p`）。
4. **公网 CDN 友好、端到端加密可靠上报**
   - `WorkManager` + `OkHttp`，支持主/备 Endpoint 自动故障转移、指数退避重试、批量打包（单批 ≤ 30 条且动态限制单包 ≤ 1.5 MiB 友好过 CDN WAF）、服务端 `accepted`/`duplicates` 幂等出队。
   - 仅 5 项核心配置（主/备 URL、`kid`、Server X25519 公钥、Bearer Token、HMAC Secret），使用 `EncryptedSharedPreferences` + Android Keystore 加密存储，支持**一键粘贴导入服务端导出的 `client_pairing.json`**。

## 目录结构

```text
ledger-capture-android/
├── vendor/AutoAccounting/   # git submodule (0 patches!)
├── wire-crypto/             # 纯 JVM Wire Contract v1 加密与签名库 (BouncyCastle)
├── upstream-hooks/          # 零 Patch 上游 LSPosed Hook 组合适配层
├── app/                     # Android APK (Room 队列、磁贴抓手、WorkManager 上报、Material 3 设置页)
├── scripts/
│   ├── sync-upstream.sh     # 一键拉取上游、跑单测 + 跨语言加密互通测试 + 编 APK
│   └── test-crypto-interop.py # Kotlin <-> Python cryptography 双向字节级加密互通验证
└── .github/workflows/build.yml
```

## 构建与测试

要求：JDK 21、Android SDK (API 36)。

```bash
# 1. 初始化 submodule
git submodule update --init --depth 1

# 2. 跑通全部单元测试（含 Wire Contract v1 测试向量）
./gradlew :wire-crypto:test :upstream-hooks:testDebugUnitTest :app:testDebugUnitTest

# 3. 跑通 Kotlin <-> Python cryptography 双向跨语言加密互通验证
python3 scripts/test-crypto-interop.py

# 4. 构建 Debug / Release APK
./gradlew :app:assembleDebug :app:assembleRelease
```

### 本地 Release 签名（绝不提交 keystore）

在仓库根目录创建 gitignored 的 `keystore.properties`（或注入对应环境变量 `LEDGER_CAPTURE_KEYSTORE_*`）：

```properties
storeFile=/path/to/your-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

## 定期同步上游 `AutoAccounting`

```bash
# 仅检查是否有上游新提交
SYNC_CHECK_ONLY=1 ./scripts/sync-upstream.sh

# 拉取最新上游、验证 0 patch、跑全套单测与加密互通测试并重新编 APK
./scripts/sync-upstream.sh
```

## 开源协议

本项目遵循与上游 `AutoAccounting` 一致的 **GNU General Public License v3.0 (GPL-3.0)**，详见 [LICENSE](LICENSE)。
