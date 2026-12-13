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
3. **纯 Root 无感订单页采集（v0.3.0）**
   - KSU 授权后的独立 Root 伴生进程通过 Android UiAutomation 监听前台窗口和内容变化，自动防抖读取订单页文本树；不注册系统 AccessibilityService、不使用快捷磁贴，也不向购物 App 进程注入 Xposed。
   - 支持淘宝 / 天猫 / 京东 / 美团 / 美团外卖 / 饿了么 / 拼多多 / 抖音 / 小红书 / 盒马 / 滴滴 / 12306 的可访问结算、支付成功和订单详情页。原始文本树保留商品与金额原文，并附带订单页类型、金额文本与内容 SHA-256；内容收据和离线队列事务提交，同页重复事件及进程重启不会重复入队。
   - 只读取已解锁屏幕上的白名单 App；非订单页不入队。不可访问的 Canvas / WebView 内容不会被虚构，超出树深度或 IPC 限制会明确报错，不静默截断。可选附带 ≤400 KiB WebP 截屏；切换 App 或锁屏时不截屏。
   - 主界面显示 Root 授权、伴生进程、LSPosed 自身激活及待传队列状态，并提供无感采集总开关。首次 KSU 授权、既有 LSPosed 作用域启用和服务端配对仍是一次性前置条件，此后无需逐单操作。伴生进程目前面向 Android 主用户。
4. **公网 CDN 友好、端到端加密可靠上报**
   - `WorkManager` + `OkHttp`，支持主/备 Endpoint 自动故障转移、指数退避重试、批量打包（单批 ≤ 30 条且动态限制单包 ≤ 1.5 MiB 友好过 CDN WAF）、服务端 `accepted`/`duplicates` 幂等出队。
   - 仅 5 项核心配置（主/备 URL、`kid`、Server X25519 公钥、Bearer Token、HMAC Secret），使用 `EncryptedSharedPreferences` + Android Keystore 加密存储，支持**一键粘贴导入服务端导出的 `client_pairing.json`**。

## 目录结构

```text
ledger-capture-android/
├── vendor/AutoAccounting/   # git submodule (0 patches!)
├── wire-crypto/             # 纯 JVM Wire Contract v1 加密与签名库 (BouncyCastle)
├── upstream-hooks/          # 零 Patch 上游 LSPosed Hook 组合适配层
├── app/                     # Android APK（Root 伴生采集、Room 队列、WorkManager 上报、Material 3 状态与设置）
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

未配置 Release 签名时仅生成未签名包，不再自动回退 Debug 证书；覆盖安装前必须用 `apksigner verify --print-certs` 比对既有 APK。v0.1.0 / v0.2.0 的 Android Keystore、加密配对配置和设备 ID 沿用，不要求重新配对。

## 定期同步上游 `AutoAccounting`

```bash
# 仅检查是否有上游新提交
SYNC_CHECK_ONLY=1 ./scripts/sync-upstream.sh

# 拉取最新上游、验证 0 patch、跑全套单测与加密互通测试并重新编 APK
./scripts/sync-upstream.sh
```

## 开源协议

本项目遵循与上游 `AutoAccounting` 一致的 **GNU General Public License v3.0 (GPL-3.0)**，详见 [LICENSE](LICENSE)。

## Root 启动诊断

启动失败时，状态卡优先显示本次伴生进程的退出码、脱敏错误摘要和末尾输出。没有标准错误时会标明是否有标准输出；没有捕获到输出也会明确提示。「Root 启动诊断 / 重试」可查看并复制本次启动的详细记录，包括授权命令、监督进程、启动阶段和 socket 错误。刷新状态不会重复请求授权；重试需要手动确认。应用不修改 KSU 的 Root Profile 或 SELinux 策略。

连接设备后，可只读收集本应用的启动诊断（必须明确指定设备序列号；若 ADB shell 未获 Root，记录会保留失败状态）：

```bash
ADB=/path/to/adb ./scripts/collect-root-diagnostics.sh SERIAL
```

收集结果仅含设备版本和本应用的启动记录，不读取配对密钥、事件数据库或全量系统日志。模拟器验证不能替代真实 KSU 设备的权限和后台存活验证。

