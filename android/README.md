# LifeCost Android 端

小米 14 Ultra / HyperOS 适配的个人记账 App，离线优先 + 局域网同步。

## 安装（首次）

1. 手机和电脑连**同一 Wi-Fi**
2. 查电脑内网 IP：`ipconfig` 里的 IPv4 地址（如 `192.168.1.8`）
3. 确保后端在跑：`cd backend && npm start`（端口 3000）
4. Windows 防火墙放行 3000 端口（首次启动后端时弹窗点"允许"，或手动放行）
5. 把 `app/build/outputs/apk/release/app-release.apk` 传到手机安装（微信文件传输助手 / 数据线 / 小米互传均可）
6. 打开 App → 服务器地址填 `http://192.168.1.8:3000` → 注册/登录

> HyperOS 提示"风险应用"时：安装页点"更多" → "仍要安装"（自签 APK 的正常提示）。

## 版本升级（永不卸载重装）

签名 keystore 已固定（本地 `android/lifecost-release.keystore` + GitHub Secrets `KEYSTORE_BASE64` 双备份，有效期到 2056 年），所有版本用它签名。

升级流程（推荐走云端 CI，手机直接下载）：
1. 改 `android/app/build.gradle.kts` 顶部：`appVersionCode += 1`、`appVersionName` 升一位
2. `git push` —— GitHub Actions 自动编译（看 [Actions 页](https://github.com/Guyao146/Life-Cost/actions)）
3. 构建完成后在 run 详情页 Artifacts 下载 `LifeCost-APK`（内含 `LifeCost-v版本-编号.apk`）
4. 新 APK 直接覆盖安装 —— 数据、登录状态全部保留

本地构建也可以：`cd android && ./gradlew assembleRelease`

**⚠️ keystore 已双备份：本地文件 + GitHub Secrets。两者都丢就只能卸载重装（本地离线数据清空）。**

## 技术要点

| 项 | 选择 |
|----|------|
| UI | Jetpack Compose + Material 3 动态取色（HyperOS 原生支持 Material You） |
| 深色模式 | 跟随系统（values-night + isSystemInDarkTheme 双层适配） |
| 边到边 | enableEdgeToEdge + insets 适配手势条/挖孔屏 |
| 本地库 | Room（离线记账可用，pendingSync 标记待同步） |
| 网络 | Retrofit + kotlinx-serialization |
| 同步 | 增量 pull/push + LWW（updated_at 新者胜）+ sync_id 幂等 |
| 自动记账 | NotificationListenerService 监听微信/支付宝支付通知，解析金额自动入账并同步（保守解析，拿不准不记） |
| 提醒 | WorkManager 每日记账提醒（自续期一次性任务，无漂移；POST_NOTIFICATIONS 运行时授权） |
| 灵动岛 | 标准通知 + `miui.focus.param`（小米超级岛/焦点通知官方协议），不支持时自动降级为普通通知 |
| 安全 | token 存 EncryptedSharedPreferences（AES256） |
| 适配 | minSdk 29 / targetSdk 35 / compileSdk 36 |

## 常见问题

**Q: 每日记账提醒 / 灵动岛（超级岛）怎么用？**
- 设置 → 打开"每日记账提醒" → 选时间。首次开启会申请通知权限（Android 13+ 必需）。
- 提醒在到点时发送标准通知，点击直达 App。
- **关于灵动岛**：代码已按小米官方协议（`miui.focus.param` param_v2 JSON）内置超级岛参数，支持焦点通知的设备会自动携带。但第三方 App 上岛需通过小米开放平台审核（公司主体 + 应用上架 + 场景预审 + 灰度），个人自用 App 无法走完该流程——因此实际显示为普通通知；若你的设备用 LSPosed 模块（如 HyperCeiler）解除了焦点通知白名单，岛参数会直接生效。
- "同步中/已同步"这类状态官方明确不允许上岛，所以选了合规的"记账提醒"场景。

**Q: 提醒不准时 / 总是延迟很久？**
- HyperOS 后台管控（冻结 App + 省电策略）会推迟 WorkManager 任务，小米设备上很常见。
- 解决：设置 → 每日记账提醒 → 点"申请忽略电池优化"，并在"自启动管理（小米）"里允许 LifeCost 自启动；省电策略建议设为"无限制"。
- App 每次回到前台会自动"自愈重排"当天的下一班提醒，杀后台后打开 App 即恢复。
- 本 App 不做绕过系统的黑科技保活（随系统更新随时失效且有风险），标准通道 + 白名单是最稳组合。

**Q: 自动记账怎么用？支持哪些 App？**
- 设置 → 打开"自动记账" → 按提示去系统设置授予 **通知使用权**（一次性授权）。
- 原理：监听支付 App 的通知，解析金额后自动记一笔并同步云端；解析不出金额的通知直接跳过，**不会记错**。
- 支持来源（可分别开关，默认仅微信+支付宝）：微信、支付宝、云闪付、小米钱包、美团、京东/京东金融、主流手机银行（工/农/中/建/招/邮储/浦发/中信/广发）。
- 手机银行注意：需在**银行 App 内**开启动账/交易提醒，否则没有通知可采集；部分银行只推大额交易。
- 自动记的账带「自动」前缀，方便核对修改。
- HyperOS 建议同时把 LifeCost 加入自启动 + 省电无限制（见上一条），否则通知可能收不到。

**Q: 同步显示"离线"？**
- 手机与电脑不在同一网络 / 后端没启动 / 防火墙拦了 3000 端口
- 登录页服务器地址是不是当前电脑 IP（IP 变了要改）

**Q: 想让手机在外网也能同步？**
部署后端到云服务器（规划书第 4 周），登录页地址换成 `https://你的域名`。

**Q: 换手机数据会丢吗？**
本地未同步的离线记录会丢（没有导出通道），已同步的在云端。建议常用 Wi-Fi 下使用，离线记账后尽快开 App 同步。
