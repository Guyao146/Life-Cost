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
| 安全 | token 存 EncryptedSharedPreferences（AES256） |
| 适配 | minSdk 29 / targetSdk 35 / compileSdk 36 |

## 常见问题

**Q: 同步显示"离线"？**
- 手机与电脑不在同一网络 / 后端没启动 / 防火墙拦了 3000 端口
- 登录页服务器地址是不是当前电脑 IP（IP 变了要改）

**Q: 想让手机在外网也能同步？**
部署后端到云服务器（规划书第 4 周），登录页地址换成 `https://你的域名`。

**Q: 换手机数据会丢吗？**
本地未同步的离线记录会丢（没有导出通道），已同步的在云端。建议常用 Wi-Fi 下使用，离线记账后尽快开 App 同步。
