# Marco Movie Android 电视 / 盒子 0.6.7（测试版）

发布日期：2026-12-06。应用版本 `0.6.7`（版本代码 `109`）；最低 Android 6 / API 23。0.6.6（108）已出包并装机，本次改动不并入已发布版本号，故顺延到 0.6.7。本次只修一个交互缺陷：**「网盘登录」界面里选不到迅雷**。

## 问题现象

0.6.6 在「网盘与账号」面板里补上了迅雷云盘卡片，卡片能看见，但点进去是空的 —— 登录页只列夸克 / UC / 百度 / 阿里四家，没有迅雷，等于迅雷登录入口是个死胡同。

## 根因

面板和登录页是两套各自维护的网盘清单：

- `AccountPanel.DRIVES`（「网盘与账号」面板）在 0.6.6 里加了 `thunder`；
- `NetdiskLoginScreen.DRIVES`（点卡片后进入的「网盘登录」页）**没加**，仍然只有四家。

卡片点击后统一走 `NetdiskLoginScreen.open(a, "thunder")`，登录页在 `DRIVES` 里找不到 `thunder`，就只画四张卡，`focusDriveKey` 也落空 —— 用户看到的就是「迅雷不见了」。

另外，迅雷的登录方式和其他网盘不一样：其余四家走手机扫码授权（`CatPawSettings.openDriveLogin` → 插件扫码页），而迅雷的设备码扫码页已被官方下线（`xluser-ssl.xunlei.com/__/auth/device/` 整页 404），只能用手机号 + 短信验证码，对应 `ThunderLogin` 面板。所以单纯往清单里加一行也不够，点击分支必须分开。

## 本次改动

- **登录页补上迅雷**：`NetdiskLoginScreen.DRIVES` 增加 `{"thunder", "迅雷云盘", "手机号 + 短信验证码"}`，副标题直接写明登录方式。
- **点击分支分流**：`NetdiskLoginScreen` 与 `AccountPanel` 两处，迅雷卡片点击后直接 `ThunderLogin.show()`，不再进扫码页；其余网盘逻辑未动。
- **状态文案分开写**：新增 `AccountPanel.driveBadge()`，迅雷显示「未登录 · 点击手机号登录」/「已登录 · 点击重新登录」，其余仍是「点击直接扫码 / 点击重新扫码」。
- **登录态判定修正**：新增 `AccountPanel.driveLoggedIn()`，迅雷改用 `ThunderCloud.isLoggedIn()`。迅雷凭据存在自己的 `SharedPreferences` 里，cookie 文件探测永远读不到，之前会一直显示「状态待确认」。
- **异步探测跳过迅雷**：两处 `DriveLoginProbe` 的 cookie 探测循环对迅雷直接 `continue`，改用自己的登录态重绘，避免探测结果把卡片刷回「状态待确认」。
- **登录页说明同步改写**：页头改为「多数网盘用手机扫码授权；迅雷云盘用手机号 + 短信验证码登录」，步骤 ① ② 不再假设一定是二维码。
- `NetdiskLoginScreen.driveKeyFromText()` 补 `迅雷` / `xunlei` / `雷鲸`，线路报错能正确归到迅雷卡片。

## 验证

- **离线流水线**（工程检查 → 预检 → 50+ 项 Java 行为回归 → 全量编译 → dex → 签名 → zipalign）**6m25s 全绿**：
  - 产物 `Movie-0.6.7-android-tv.apk`，`62,605,893` 字节，`sha256 a103aa723e43caa2cdfb1ecd5d9341efbc54f3b19d63d113d2d5db2a9a76cb56`；
  - `versionCode 109` / `versionName 0.6.7`（`aapt2 dump badging` 实读）；
  - 签名 sha256 `7fa0b675…5be2` 与既有发布一致，可覆盖安装。
- **装机实测**（TCL `tc8000_ay30a2`，Android 11，1920×1080）：
  - 「网盘与账号」面板迅雷卡片文案为「未登录 · 点击手机号登录」；
  - 遥控器可正常聚焦该卡片，点击后弹出「迅雷云盘登录」面板（手机号 / 发送验证码 / 短信验证码 / 登录）；
  - 包内 dex 实证含 `手机号 + 短信验证码` / `按提示登录` / `迅雷则填写短信验证码` / `点击重新登录` 等新文案。

## 已知限制

- 短信验证码需人工输入，登录完成后的云端起播链路仍需一次人工确认。
- 迅雷云解析本身的行为与 0.6.6 一致（见 [0.6.6 说明](android-tv-v0.6.6-thunder.md)），本次未改动。
