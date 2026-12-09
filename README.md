# LedgerCapture Android (GPL-3.0)

LedgerCapture 把用户明确授权读取的微信和支付宝可见支付通知整理成结构字段，经加密发送到个人账本。Android 10 及以上可使用。

## 开启与暂停

1. 在「设置」保留已有配对，或导入服务端提供的 `client_pairing.json`。
2. 在「状态」开启「采集支付通知」，并在 Android 通知使用权页面授权 LedgerCapture。
3. 返回「状态」确认系统已授权且监听已连接。页面同时显示待传队列、最近上报成功、最近异常及本应用的电池优化和后台限制。

关闭「采集支付通知」或在系统设置撤销通知使用权会停止采集并暂停上报。新版本的待传记录留在本机，在重新授权后续传。同包名、同证书升级保留配对和设备身份。升级后需明确开启新监听服务，旧版采集队列留在原数据库中。

系统后台限制或 HyperOS 省电策略可能使监听断开或推迟上报。可从「状态」查看本应用的电池和后台设置。授权及开关都开启时，可从页面请求重连，系统和 WorkManager 也会尝试恢复。连接状态表示 Android 监听器是否已绑定。后台自启动和通知到达仍由系统及支付应用决定。

## 通知范围

微信 `com.tencent.mm` 和支付宝 `com.eg.android.AlipayGphone` 都须匹配官方发行证书、Android 通知类别或支付频道，以及可识别的通知模板。已付款、已收款、退款、待付款及方向未核实分别处理。通知缺少明确人民币金额或付款身份无法确认时，采集端会跳过。聊天、验证码、群组汇总等通知不进入队列。

通知是付款线索。各 Android、HyperOS、微信和支付宝版本是否发出可识别的消费提示，取决于支付应用、渠道和系统通知设置。纯应用内提示、被系统折叠或隐藏的通知、只显示「你有一条新消息」的提醒、没有金额的通知，以及无法区分的对话通知均无法用本渠道补齐。票据行项目由服务端从已授权票据来源补齐，通知时间是系统发布时间。后台限制或断连期间错过的通知也可能缺失。

## 上报契约

- 通过现有设备配对与 Wire Contract v1，经 HTTPS、X25519、HKDF-SHA256、AES-256-GCM、Bearer 和 HMAC-SHA256 上报。WorkManager 负责断网续传及退避。主备切换和重试生成新信封，沿用稳定事件哈希，服务端返回完整确认才出队。
- `source` 为 `payment_notification`，`app_pkg` 为钱包包名。`raw_payload` 是结构 JSON 字符串，包含 `direction`、`amount_minor`、`currency`（CNY）、`occurred_at_ms`，通知有明确字段时还含 `merchant` 和 `transaction_id`。`meta` 固定为 `schema_version=1`、`provenance=authorized_android_notification`。正文和附件均不上报。
- 同一钱包、方向和官方交易号去重。缺少交易号时，以本设备上的通知实例去重，后续独立通知可能无法关联。通知仅作为付款旁证，尤其不能将 `pending` 或 `unverified` 当作扣款。

## 构建与测试

要求 JDK 21 和 Android SDK API 36。

```bash
./gradlew :wire-crypto:test :app:testDebugUnitTest
python3 scripts/test-crypto-interop.py
./gradlew :app:assembleDebug :app:assembleRelease
```

Android 测试默认使用隔离的通知样例和本地模拟 HTTP 服务。要联调真实 Python 接入口，启动使用临时数据库和临时密钥的 `personal-ledger` 本机实例，将 `LEDGER_CAPTURE_INTEROP_PAIRING_FILE` 指向该实例导出的配对文件，再运行 `:app:testDebugUnitTest`。

默认 Release 构建输出未签名 APK。正式升级包使用 v0.1.0 的原发布密钥，签名通过仓库外的 `LEDGER_CAPTURE_KEYSTORE_PATH`、`LEDGER_CAPTURE_KEYSTORE_PASSWORD`、`LEDGER_CAPTURE_KEY_ALIAS`、`LEDGER_CAPTURE_KEY_PASSWORD`，或未纳入版本控制的根目录 `keystore.properties` 注入。发布前用 `apksigner verify --print-certs` 和 v0.1.0 核对证书。

## 上游版本

`vendor/AutoAccounting` 保留为上游版本参考。Android 应用的构建和测试只使用 `app` 与 `wire-crypto` 模块。

## 开源协议

本项目遵循与上游 `AutoAccounting` 一致的 **GNU General Public License v3.0 (GPL-3.0)**，详见 [LICENSE](LICENSE)。
