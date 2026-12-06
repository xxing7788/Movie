# Marco Movie Android 电视 / 盒子 0.6.6（测试版）

发布日期：2026-12-06。应用版本 `0.6.6`（版本代码 `108`）；最低 Android 6 / API 23。0.6.5（107）已作为正式版发布，本次改动不并入已发布版本号，故顺延到 0.6.6。本次为测试版更新，只做两件事：根治 🧲4K 原盘（POMO）磁力播放报「服务器无法访问」，以及新增迅雷云盘云解析磁力（登录迅雷后可把磁力交给云端离线，直接起播）。其余播放链路、片源解析与界面未改动。

## 本次更新

- **🧲4K 原盘（POMO）磁力播放报「服务器无法访问」根治**：
  - 根因一：POMO 详情页下发的剧集地址是 **base64url 编码的磁力串**（不是 `magnet:?` 字面量），而播放入口只认字面量，编码形式永远进不了内置 `MagnetStream`（jlibtorrent）引擎，直接落到「不支持的协议」分支。新增 `Cms.magnetFromUrl()`，同时识别 `magnet:?` 与 base64url 磁力（含 `@文件序号` 后缀），播放入口统一改用该判定。
  - 根因二：bundle 等种子元数据 45s + 等节点 8s，磁力解析起步就要 53s，而宿主 `host.cjs` 请求预算 30s、`CatPawHost` 读超时 35s 必然提前掐断，bundle 连回话机会都没有。现按路径分级放宽：`play` / `_mm_live` / `/stream` 请求预算 30s → **150s**、读超时 35s → **155s**，列表/搜索/详情等仍为 30s；磁力加载遮罩预算 60s → **180s**，普通线路仍为 60s。超时链路保持 host 150s < Java 155s < 遮罩 180s，不会出现客户端先放弃。
  - `MediaOptions`：`play` 返回空地址但剧集本身是磁力时保留磁力交给内置引擎，不再报「不支持的协议」。
  - `CatPawHost` 新增 `hostErrorText()`，把 `source_request_timeout` 等机器码翻成可操作中文；504 且 `phase=source` 时提示「磁力线路解析超时，请重试或换线路」。
- **迅雷云解析磁力（新增）**：
  - 新增 `ThunderCloud`：短信登录与 token 刷新、设备签名与 captcha 初始化、云添加、任务轮询（带百分比进度，最长 150s）、列目录挑最大视频、取播放直链、失败兜底，零第三方依赖。
  - 新增 `ThunderLogin`：手机号 + 短信验证码面板，凭据只存电视本机 `SharedPreferences`，不上传、不写日志。
  - `PlaybackController.magnetPlayer` 改为分发器：已登录迅雷走云端解析，失败给「改用本地 P2P / 重试 / 重新登录」三个出口；未登录首次播放弹「迅雷云解析（推荐）/ 本地 P2P」并记住选择。原 P2P 实现仅重命名为 `p2pMagnetPlayer`，方法体未改动。
- **网盘与账号面板补上迅雷云盘卡片**：
  - 新增 `DriveSpec("thunder", "迅雷云盘", …)` 一级卡片（动作码 `thunder` / `panxunleiuser` 交给已导入配置的网盘插件处理），并补 `thunder.txt` / `.xunlei` / `xunlei.txt` / `thunder_cookie.txt` / `xunlei_cookie.txt` / `.xunlei_user.pg` 六种凭据文件名识别。
  - `NetdiskGate` 线路关键词补 `thunder` / `xunlei` / `迅雷` / `雷鲸`，迅雷线路可正确归类为网盘线。

## 迅雷云解析的关键协议结论

以下均为本地用真实账号实测得出，与 PikPak 那套形状相似但细节不同：

| 环节 | 结论 |
| --- | --- |
| 登录 | 设备码扫码流程已作废（`xluser-ssl.xunlei.com/__/auth/device/` 整页 404，只剩 API）；改用 `sendsms` → `smslogin` → `/v1/auth/signin/token` |
| 云添加 | `POST /drive/v1/files` + `upload_type=UPLOAD_TYPE_URL` + `folder_type=DOWNLOAD`；`POST /drive/v1/tasks` 服务端直接 **501 unimplemented** |
| 任务查询 | `GET /drive/v1/tasks?type=offline`，返回的 `file_id` 是**目录**，需再 `GET /drive/v1/files?parent_id=` 列子文件 |
| 取直链 | `GET /drive/v1/files/{id}?space&usage=PLAY`，captcha action 必须是 `GET:/drive/v1/privilege/USER_SECURITY_TOKEN`（用 `GET:/drive/v1/files` 会 400） |
| 播放直链 | 必须带 UA `AndroidDownloadManager/10 (Linux; U; Android 10; Android Build/unknown)`，否则 403 + `X-Xos-Err-Desc: 15` |

实测样本（公有测试种子 Big Buck Bunny，276 MB）：提交后约 **6 秒**转为 `COMPLETE`，直链 Range 请求返回 `206`、`content-range: bytes 0-1023/276134947`、头部 `ftypisom`。

## 验证范围与构建记录

- **本地协议联调（真实账号，非模拟）**：短信登录 → 云添加 → 轮询 → 列目录 → 取直链 → Range 探测全链路通过；`POST /drive/v1/tasks` 的 501、直链 403 的 UA 依赖、captcha action 三项均为实测踩坑结论。
- **自动化构建与回归校验**（源码已变基至 `origin/main` 的 `4c90068`，构建时 `git_dirty: false`）：仓库自带离线流水线（工程检查 → 预检 → 50+ 项 Java 行为回归，含 ResolveUiFlow、HlsVodPrefetch 92 项、api23 回调检查 → 全量编译 → dex → 签名 → zipalign 校验）**6m17s 全绿**。
  - 产物：`Movie-0.6.6-android-tv.apk`，`62,605,893` 字节，`sha256 2e9a239662eebb354faada2d9c06542c0d42cd748fe26480c228483b5f618774`；
  - 签名：`signature_verified: true`、`zipalign_verified: true`，签名 sha256 `7fa0b67512ddc7bfc75af7c45d5290d893b9bac899e961ab6990a4dd3ff55be2`，与既有发布一致，可 `adb install -r` 覆盖安装；
  - 包内实证：`assets/catpaw/host.cjs` 含 `(playRequest ? 150000 : 30000)`；`classes2.dex` 含 `magnetFromUrl` / `loadingBudget` / `hostErrorText` / `ThunderCloud` / `ThunderLogin` / `UPLOAD_TYPE_URL`。
- **未覆盖**：真机（电视）装机验证。构建机与电视不在同一网络时段内完成，登录面板与云端起播需装机后人工点一次确认。

## 已知限制

- 冷门种子可能云端解析失败或很慢（无缓存、无做种），失败时按提示回退本地 P2P 即可。
- 每次云解析都会在迅雷云盘「下载」目录留一份文件，长期使用需自行清理，否则会顶到容量上限。
- 磁力走本地 P2P 时仍受做种情况影响，放宽超时只能覆盖「解析慢」，救不回「完全没人做种」。
