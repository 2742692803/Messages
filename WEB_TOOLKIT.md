# SMS WebToolkit 集成说明

本仓库在 Fossify Messages 基础上集成了 **SMS WebToolkit** 的 root 守护进程与 Web/API 服务，保留 Messages 原有全部功能（原生短信、MMS、备份、拦截、主题等）。

## 入口

在 Messages 中打开 **设置 → Web service & API**（`WebToolkitActivity`）。

## 工作方式

```
设置 → Web service & API
   │
   ├─ 申请 root（su，支持 Magisk / KernelSU / APatch）
   ├─ 有 root：把 assets/sms-webtoolkit/ 部署到 /data/adb/sms-webtoolkit/
   │    └─ 以 root 启动常驻 HTTP 守护进程（setsid nc -L -p 8080 sh bin/handler.sh）
   │       └─ 独立于 App 生命周期，退出 App 后继续运行
   │    └─ 点「🌐 浏览器打开」调用系统浏览器访问（自动带上已配置的安全入口）
   └─ 无 root：也能进入并修改/保存配置，授权后点「启动/重启」生效
```

控制端为**纯原生界面**（无 WebView），只负责：
- 启动/重启/停止守护进程、查看状态与日志
- 配置服务端口、监听范围、访问密码、开机自启
- **🔒 安全入口管理**：随机 / 关闭 / 设置（自定义入口），显示状态与完整访问地址，点击空白处关闭
- 用系统浏览器打开网页（自动带上已配置的安全入口）

## 网页与 API

网页端为单设备形态，输入密码后直接进入短信页面（查询会话、详情、root 静默发送）。

- **默认端口**：8080；**默认密码**：`123456`
- **安全入口**：仅未登录访问网页时需要；登录成功后跳回根域名
- **API Token**：网页登录后点右上角「API Token」可随机生成多个 token，每条附带可复制的 `curl` 测试命令；带任一 token 调用 `/api/*` 无需安全入口前缀，两者共存
- **测试命令地址**：跟随浏览器地址栏域名；回环地址时改用服务所在设备的局域网 IP（优先 wlan0）

详见 SMS WebToolkit 主仓库 <https://github.com/2742692803/sms-webtoolkit> 的 [APP.md](https://github.com/2742692803/sms-webtoolkit/blob/main/APP.md) 与 [API.md](https://github.com/2742692803/sms-webtoolkit/blob/main/API.md)。

## 源码位置

| 路径 | 说明 |
|------|------|
| `app/src/main/assets/sms-webtoolkit/` | root 守护进程：shell HTTP 服务 + `SmsSender.dex` + 手机端网页 |
| `app/src/main/kotlin/org/fossify/messages/activities/WebToolkitActivity.kt` | 原生控制端（root 部署、启停、配置、日志、浏览器打开） |
| `app/src/main/AndroidManifest.xml` | 注册 `WebToolkitActivity` 与 `INTERNET` 权限 |
| `app/src/main/res/layout/activity_settings.xml` | 设置页「Web service & API」入口 |
| `app/src/main/kotlin/org/fossify/messages/activities/SettingsActivity.kt` | 入口点击绑定 |

## 注意

- 与独立安装版 `sms-webtoolkit-app.apk` 共用 `/data/adb/sms-webtoolkit`、`/data/adb/service.d/sms-webtoolkit.sh` 与 8080 端口，**不要同时启用两者**。
- 守护进程使用 root 直接读写 `content://sms` 并通过 `app_process` + `SmsSender.dex` 静默发送，绕过厂商对 `SmsManager` 的 hook。
- 本功能仅用于个人自有设备；数据目录与 API 凭证不会随 APK 分发。
