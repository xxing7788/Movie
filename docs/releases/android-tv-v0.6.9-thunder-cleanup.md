# Android 电视 0.6.9 测试版：迅雷云解析后自动清理云盘（可开关）

发布日期：2026-12-06。应用版本 `0.6.9`（版本代码 `111`）；最低 Android 6 / API 23。

本次只做一件事：给「迅雷云解析」补一个可选开关 —— 看完或退出播放后，把这次云添加进迅雷云盘的那个条目自动删掉，省得云盘里越堆越多、空间被原盘撑满。其余播放链路、片源解析、界面未改动。

## 为什么需要这个开关

迅雷云解析的工作方式是「把磁力提交到云端离线下载 → 云端缓存完成 → 取直链播放」。也就是说，每看一部片子，迅雷云盘里就多一个条目，原盘动辄几十 GB。看完不清理，云盘很快会被这些一次性条目占满；手动去 App 或网页删又很麻烦。所以做成「播完自动删」的选项，默认关闭，由用户在设置里自己决定。

## 设置项

路径：**设置 → 片源与直播 → 播放结束自动清理迅雷云盘**（默认关闭）。

- 打开后，用迅雷云解析起播的片子会在**退出播放 / 播完 / 切集** 10 秒后从迅雷云盘移除。
- 只删「本应用通过磁力云添加新建的那个条目」，用户自己上传、收藏、别人分享的文件永远不会被碰。
- 同一页下新增「清理范围」说明项，点开是一段文字说明，讲清上面三条。
- 删除失败不会反复弹窗，条目会留在本机待清理列表（最多 20 条、保留 3 天），下次云解析时顺手补删一次。

## 实现

- **登记链路**：`ThunderCloud` 新增 `bindPlayback()` / `armPlayback()` / `releasePlayback()` 三段式。云添加拿到 `file_id` 时先「登记」；真正的直链要起播时才「武装」（`PlaybackController` 的 `onReady` 回调里调 `armPlayback(url)`，并比对直链一致，避免把「解析了但没播」的条目也删掉）；退出播放走 `releasePlayer()` → `releasePlayback()`，开关打开才排 10 秒延时删除，10 秒内又点回同一个片子会撤销这次清理。
- **删除接口**：`DELETE /drive/v1/files/{file_id}`，captcha action 为 `DELETE:/drive/v1/files/{id}`。实测该路径存在（未带凭据返回 `400 invalid_argument`，而非 404/501；`POST .../trash`、`DELETE /drive/v1/files` 都是 `501 unimplemented`），所以只认这一个。服务端不认 captcha action 时会自动再发一次不带 token 的请求。
- **失败兜底**：删不掉的条目进 `cleanup_pending`（`SharedPreferences` JSON 数组），`flushPending()` 在每次云解析开始时补删，超过 3 天或超过 20 条自动丢弃，不会无限堆积。
- **设置存储**：`Prefs.THUNDER_CLEANUP = "thunder_cleanup_after_play"`，已加入 `Prefs.KEYS`（备份/恢复会带上这个开关），键表长度断言 46 → 47（`ReviewFixChecks`、`Wave2AndroidWireChecks` 两处同步）。
- **测试夹具**：`PlaybackPublication.template` 补了 `Prefs` / `ThunderCloud` 两个桩类与 `MainActivity.prefs` 字段，因为 `releasePlayer()` 的方法体被整段抽出来单独编译，新增调用需要同名桩。

## 构建与验证

- 离线流水线 7m01s 全绿（工程检查 → 预检 → 50+ 项 Java 行为回归 → 全量编译 → dex → 签名 → zipalign）。
- 产物 `Movie-0.6.9-android-tv.apk`，62,609,989 字节，`sha256 50ea3969299ec552e36a25b1c61da94f5aa5f0eb2209a90403c0009cbe448671`，`versionCode 111`，签名与既有发布一致，可覆盖安装（迅雷登录态、历史记录均保留）。
- 已在 TCL `tc8000_ay30a2`（Android 11）覆盖安装并实测：
  - 设置页顶部显示 `Movie 0.6.9`；
  - 「片源与直播」页出现「播放结束自动清理迅雷云盘」，初始为「关闭」，点一下变「开启」；
  - 「清理范围」弹窗文案完整、无裁切；
  - 强杀重启后开关仍为「开启」（已持久化）；
  - 全程无 `FATAL EXCEPTION`。
- **未实测**：真实起播后的自动删除。需要一次完整的「云解析 → 起播 → 退出播放」流程，日志里应出现 `cleanup bind` / `cleanup armed` / `cleanup scheduled in 10s` / `cleanup removed`（失败则是 `cleanup failed ...` + 待清理列表）。

## 已知边界

- 只在「本应用云添加」这条链路上生效。通过迅雷 App、网页或其它客户端加进去的文件不会被删。
- 开关关闭时仍会走登记与武装，只是 `releasePlayback` 直接返回，不动云端（方便用户随时打开而不用重新播一遍）。
- 删除是直接从云盘移除（服务端回收站可找回，一般保留一段时间）。
- 云端缓存中的条目在删除时可能返回任务态错误，这类条目会进待清理列表，下次再试。
