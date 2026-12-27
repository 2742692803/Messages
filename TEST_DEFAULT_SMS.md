# 测试分支：默认短信 App 使用普通应用权限查询短信

分支：`test/default-sms-query`

## 目的

守护进程以 root 启动，原先所有 `content://sms` 查询都以 root 身份执行。本分支测试：**当本应用已被设为默认短信 App 时，是否可以用普通应用权限（不依赖 root 读短信）完成查询**，并在失败时回退到 root，保证兼容性。

## 实现

### 免 root 运行与模式切换

控制页新增 **「🔄 运行模式（root / 免 root）」** 按钮，可切换三种模式（保存到本机）：

| 模式 | 行为 |
|------|------|
| 自动（默认） | 有 root 授权用 root 守护进程，否则以 App 自身 UID 启动免 root 测试服务 |
| 强制 root | 使用 `/data/adb/sms-webtoolkit` 与 root 守护进程（需 root 授权） |
| 强制免 root | 不依赖 root：直接以 App UID 执行 `sh <私有目录>/bin/start.sh`，用 `nc -L` 监听端口，数据目录为 App 私有 `filesDir/sms-webtoolkit-data` |

免 root 模式下 `core.sh` 检测到 `id -u != 0`，直接以当前 App 身份执行 `content query --uri content://sms`，即**普通应用权限查询**，写 `query_mode=app`。切换模式时会先按旧模式停掉服务，再部署启动新模式，避免端口冲突。

### 默认短信 App 普通权限查询（root 模式）

1. 部署时 `WebToolkitActivity` 把应用身份写入 `/data/adb/sms-webtoolkit/app_identity.conf`：
   ```
   APP_PKG=org.fossify.messages
   APP_UID=<android.os.Process.myUid()>
   ```
2. `core.sh` 新增 `load_app_identity` / `is_default_sms_app` / `query_sms_as_app`：
   - 通过 `settings get secure sms_default_application` 或 `cmd role get-holders android.app.role.SMS` 判断是否默认短信 App
   - 若是，则用 `su <APP_UID> -c "content query --uri content://sms ..."` 以普通应用 UID 身份查询（受 `READ_SMS` 等普通权限约束）
   - 若权限被拒绝或返回非零，自动回退到原 root 查询
3. 每次查询把当前模式写入 `/data/adb/sms-webtoolkit/query_mode`（`app` 或 `root`），控制页「设置 → Web service & API」状态区会显示：
   - 默认短信 App：是 / 否
   - 短信查询模式：普通应用权限（su <UID>） / root / 未查询

## 测试步骤

1. 安装本分支构建的 APK，打开 **设置 → Web service & API**，点「启动/重启」授权 root。
2. 系统设置里把 Messages 设为**默认短信应用**。
3. 回到控制页，点「🌐 浏览器打开」，输入密码登录后查询短信。
4. 查看控制页状态区的「短信查询模式」：
   - 显示 `普通应用权限（su <UID>）` 且短信列表正常 → 测试通过
   - 显示 `root` → 普通权限查询被系统拒绝，已自动回退
5. 取消默认短信应用后重复查询，应显示 `root`，功能仍正常。
6. 测试发送短信仍走 root 静默（`SmsSender.dex`），不受本分支影响。

## 验证记录

- shell 语法检查通过
- Gradle `:app:assembleFossDebug` 构建成功
- 模拟 `su` 脚本验证：普通权限成功 → `mode=app`；权限拒绝 → 自动回退 `mode=root`
