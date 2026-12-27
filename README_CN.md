# Fossify Messages · SMS WebToolkit 集成版（中文说明）

本仓库基于开源项目 **[Fossify Messages](https://github.com/FossifyOrg/Messages)**，在其完整功能之上集成了 **SMS WebToolkit**：以 root 权限运行常驻 HTTP 守护进程，提供本机/局域网 Web 短信页面与 API 服务。

> **上游原项目**：<https://github.com/FossifyOrg/Messages>（GPL-3.0，由 FossifyOrg 维护）  
> 本仓库仅作个人集成与定制，尊重并保留原项目许可证与版权声明，详见 [LICENSE](LICENSE)。  
> SMS WebToolkit 独立版源码：<https://github.com/2742692803/sms-webtoolkit>

## 保留的原项目功能

- 原生短信 / MMS 收发、群聊、会话归档与回收站
- 短信备份与导入导出、定时发送、联系人与 vCard
- 黑名单号码 / 关键词拦截、锁屏隐私、自定义主题与多语言
- 完全开放源码、无广告、不依赖 Google Play 服务

## 新增的 WebToolkit 功能

在 **设置 → Web service & API** 中打开原生控制端（无 WebView）：

| 功能 | 说明 |
|------|------|
| 启动/重启服务 | 申请 root 授权，把内置守护进程部署到 `/data/adb/sms-webtoolkit` 并启动常驻服务（独立于 App 生命周期） |
| 停止服务 | 结束守护进程 |
| 🔒 安全入口 | 随机 / 关闭 / 设置自定义入口；仅未登录访问网页时需要，点击弹窗空白处关闭 |
| 🌐 浏览器打开 | 调用系统浏览器打开 `http://127.0.0.1:8080/`，自动带上已配置的安全入口 |
| ⚙ 配置 | 服务端口、监听范围、访问密码、开机自启 |
| 日志 | 查看守护进程 `server.log` 最后 60 行 |

无 root 时也能进入 App 并预置配置，获得授权后点「启动/重启」即可生效。控制端已适配深色模式与 Messages 主题。

### 网页与 API

- **单设备定位**：输入密码（默认 `123456`）后直接进入短信页面，无设备管理界面
- **安全入口与 API Token 共存**：网页登录后点右上角「API Token」可随机生成多个 Token，带任一 Token 调用 `/api/*` 无需关心安全入口前缀；每条 Token 附带可复制的 `curl` 测试命令
- **测试命令地址**：跟随浏览器地址栏域名；若为回环地址（`localhost` / `127.x.x.x`），则显示服务所在设备的局域网 IP
- 详细 API 文档见 [SMS WebToolkit 仓库的 API.md](https://github.com/2742692803/sms-webtoolkit/blob/main/API.md)

## 构建

需要 JDK 17+、Android SDK Platform 36 与 Build Tools 36.0.0：

```bash
./gradlew :app:assembleFossDebug
# 产物：app/build/outputs/apk/foss/debug/messages-27-foss-debug.apk
```

发布版本可配置 `keystore.properties` 后执行 `./gradlew :app:assembleFossRelease`。

## 注意事项

- 守护进程需要 root 权限（Magisk / KernelSU / APatch），用于读写 `content://sms` 及通过 `app_process` + `SmsSender.dex` 静默发送短信
- 与独立版 `sms-webtoolkit-app.apk` 共用 `/data/adb/sms-webtoolkit` 与 8080 端口，**不要同时启用**
- 密码、会话、API Token 等数据保存在 `/data/adb/sms-webtoolkit`，不会随 APK 分发
- 本工具能读取设备全部短信（含验证码），仅供个人自有设备学习与自用，请自行确保符合当地法律法规

集成细节见 [WEB_TOOLKIT.md](WEB_TOOLKIT.md)。
