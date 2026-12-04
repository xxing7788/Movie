# 统一电视更新与资源采样入口

## 默认只做离线计划

入口：`scripts/tv_update.py`。未指定 `--mode` 时等同 `--mode plan`。

必须提供最终完整管道的 `pipeline-validation.json`、已有 SDK/JDK、全新输出目录。可用 `--apk` 指向交付包副本，但其内容必须与管道中的 **TV 包**完全相同。

离线计划核验：管道与发布凭据哈希、当前完整源码/构建输入集合、强制回归、JAR/DEX、工程日志、APK CRC/重复项、实际 DEX 与回归 DEX相同、原生库合同，以及真实 aapt/apksigner/zipalign 结果。不用“JSON 声称已签名”代替实际验证，也不把移动版混作 TV 包。只读公开 APK 签名，不读取密钥或密码。

示例中的变量需指向本机实际最终管道；`$Out` 必须每次使用新的目录。

```powershell
$R = 'C:\workspace\Movie'
$Python = 'C:\Python\python.exe'
$Sdk = 'C:\Android\build-tools'
$Jdk = 'C:\Java\jdk'
$Pipeline = "$R\android\build\device-entry-phase15-20261130\pipeline-final-v2\pipeline-validation.json"
$Out = "$R\android\build\tv-offline-plan-new"
& $Python -X utf8 "$R\scripts\tv_update.py" --pipeline $Pipeline --sdk $Sdk --jdk $Jdk --out $Out
```

该模式不构造设备对象、不调用 ADB、不连接网络、不启动/静音/播放。输入改变、检查失败、输出重名均拒绝，已有证据不覆盖。

## 有明确电视窗口后才允许安装

在上述参数基础上，明确添加：

```text
--mode install --confirm-tv-available --adb <现有adb完整路径> --device 192.168.1.100:5555
```

这些只是使用说明，**不是当前已获准或已经执行的电视操作**。地址必须是用户当前确认的一台私有局域网 IPv4:port。未确认窗口会在任何 ADB 命令前退出；无设备发现/扫描或自动重试。已连接则直接查询；只有明确加 `--connect-once` 才向同一指定地址连接一次。脚本不处理网络 ADB 开关。

安装顺序：
1. 全部离线验证通过后，查询指定电视在线状态、现有单 base 包、UID/版本/哈希、SDK 与 ARM32 ABI。
2. 把现有已安装 APK 拉取到新输出目录，检查备份内容与设备哈希、实际包名/版本和签名。**只备份 APK，不导出账号或应用数据。**
3. 再次核对电视/本地 APK 未变，写入安装前状态日志，只执行一次 `adb -s <指定地址> install -r <候选包>`。
4. 安装后实际包哈希/版本/UID必须匹配，才记录 `installed=true`。同 UID + 未清数据不等于已人工确认账号/订阅/历史内容完好，仍需功能回归。

拒绝降级、签名不同、分包未知状态、备份失败、来源改变、SDK/ABI 不支持。不加 `-d`，不卸载、不清数据、不自动更改 TCL 安装策略、权限或账号/播放器参数。系统阻拦时记录失败，走正常授权安装流程，不套用旧脚本的策略改写。安装不会自动打开 App、切节目或改音量。

超时记为“尝试过、结果待核实”，不能当未安装而盲目再装；校验失败也不自动回退。`operation.json` 留下备份位置/哈希和各阶段。相同 versionCode 可在再次确认窗口并核对签名后正常 `install -r` 回退；跨版本的降级限制仍存在，备份文件不等于保证任意版本可无损降级。

## 只读采样

使用 `--mode sample`，同样必须窗口确认和指定设备；添加 `--sample-role baseline|candidate`、内置 `--scenario`、`--samples`（1..120）和 `--interval`（1..30 秒）。

- candidate：实际安装包哈希必须为本次已验证 TV 候选。
- baseline：还必须提供 `--expected-baseline-sha256`，与实际安装包一致才能标为基线；不能凭版本名判定。
- 场景 ID 固定为无隐私的内置值，例如 `home_idle`、`category_roundtrip`、`playback_steady_exo`、`seek_recovery_exo`、`live_steady_exo`。不接收影片、媒体 URL、Token 作为标签。
- 不启动 App、不开始播放、不静音、不改设置。当前主进程未运行则拒绝；场景需在已获准的功能测试中进入后再采样。
- 每一行读数前后重新核对 PID，期间进程变化则丢弃混合行、标为不完整。当前身份检查是 PID，不含 `/proc` 启动时刻，极快 PID 重用仍是限制。
- 失败/不可读的指标为 `null`，不能用错误命令的 stdout 冒充成功数据。输出每种指标实际可读次数。`complete` 仅指采样行数与 PID 检查完成，不代表所有指标可读或性能验收通过。
- 只涵盖 App 主进程 PSS/Java/Native/Graphics 及线程/FD；不代表解码器/系统/独立 Node 等子进程，更不是帧率、首帧或画面正常证明。

A/B必须同一电视、同场景、相同内核/片源/清晰度/设置与相近热身状态，记录实际操作轮次。不要以无对照的一次 PSS 下降或截图黑色视频层宣称收益。遇到缺失指标、账号/源不可用、画面不可见，应标“未验证/外部限制”，不得自动判通过。

旧 `collect_tv_resource_snapshot.py` 独立入口保留，但仍要求确认、指定目标和新输出文件。所有旧安装脚本视为历史工具，不是这个入口的隐式后备。

## 本地测试与证据边界

`android/tests/tv_update_checks.py` 使用假设备/假工具及合成文件测试准入、备份、安装失败/超时、签名/UID/版本、角色错配、PID 混合和未知指标。完整管道强制执行该测试，不能漏跑或重标成预期失败。对旧采样脚本的三项反向对照也仅使用模拟 ADB。

最终还需单独用本机实际 SDK/JDK 对真正候选运行离线 plan；只有这一步能支持“真实 APK 工具校验通过”。模拟安装测试不能支持“已安装电视”或“性能有改善”。
