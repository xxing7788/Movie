# 独立维护版与 GitHub 发布

目标仓库：`xxing7788/Movie`（公开）。本文件描述发布约定，
不是远端仓库、Release 或电视更新已经验收的证明。

## 显示名与安装包

原生 Android TV/mobile 显示名为 `Movie`，正式 APK 使用 `Movie-<版本>-android-tv.apk` /
`Movie-<版本>-android-mobile.apk`。包名、签名、备份/同步协议标识不变，保留覆盖升级和旧数据。
原项目图标及版权资产保留，不把原作者署名改成新作者。

## 范围与兼容性

- 保留原作者 Pilipala、GPL-3.0-only、NOTICE 和第三方声明；本维护分支非原作者官方发布。
- 维护工作集中于原生 Android TV；Android mobile 共享代码可构建，不能冒称已实机验收。
  其他平台源码保留原状，其旧更新服务不在此次 Android 发布范围内。
- 包名保持 `com.pilipala.marcomovie`，仅本地使用现有签名覆盖；不上传密钥或口令。
- 首次迁移版本预定 Android TV `0.6.3 / 101`，mobile `0.6.3 / 102`。
  两端包名相同但用途不同，不互相覆盖，也不把更高版本码当成可跨平台安装的授权。
- 播放器、金牌登录/预取、猫源 DURL/CDN/Range 等既有修复不回退；未复现的间歇卡顿仍未关闭。

## 账号更名

当前维护者账号为 `xxing7788`。App 的元数据、APK 白名单、打包清单与文档均使用
`xxing7788/Movie`，不依赖旧账号地址跳转。此前未正式发布的旧地址构建不能作为新版发布资产。

## 更新链路

Android 原生更新器只读取本仓库 `main/updates/` 下的
`android-tv.json`、`android-tv-preview.json`、`android-mobile.json` 和
`android-mobile-preview.json`。不再读取原仓库、原镜像或旧版公共根 feed。

正式 Release tag 为 `android-tv-v<版本>` 或 `android-mobile-v<版本>`；
预览 tag 末尾加 `-preview`，必须与元数据 prerelease 一致。
APK 必须命名为 `Movie-<版本>-android-tv.apk` 或
`Movie-<版本>-android-mobile.apk`。各版严格隔离。

下载直连 GitHub；仅接受 GitHub 官方资源重定向，不携带账号认证。
失败只对同一资产进行有限重试，不切原版或第三方代理。
续传检查 Content-Range，完成后校验体积、SHA-256、包名、版本、平台及现有签名。
安装由用户确认，不是静默安装。网络失败不影响现有版本。

## 本地发布顺序

1. 审查 staged 内容和全部待推送历史；仅上传本仓库受维护源码，不上传诊断工作区。
   `scripts/repository_guard.py` 是已知模式检查，不能替代人工审查。
2. 提交源码，执行完整 `scripts/android_pipeline.py` 和独立完整重建比较；参见
   `ANDROID_OFFLINE_BUILD.md`、`MAINTAINED_BUILDS.md`。不得以旧包诊断凭据替代新包验证。
3. 用 `scripts/prepare_github_release.py` 从当前干净提交对应的严格构建结果准备
   APK、校验文件和更新 feed。它不联网、不签名、不上传，也不操作电视。
4. 先上传对应 tag 的 APK 和 SHA-256，真实读取验证成功后再提交四个 feed。
   不覆盖已发布的同版本资产；修复必须递增版本码。
5. 在指定电视上验证首次同签名迁移与数据保留；之后补测真实 GitHub 检查、下载、
   续传和用户确认安装。不把本地 staging 当作发布/验收完成。

不配置远端签名 Runner，不把本机密钥放进 GitHub Secrets。
旧镜像同步工具仅保留为原项目历史工具，本维护版不运行它进行发布。

## 公开资料边界

用户账号、Cookie、PIN、配置备份、观看历史、私有订阅和签名材料不属于公开源码。
作者授权公开的去私钥服务组件见 `extensions/catpaw-service/`；原含钥程序及本机密钥配置不发布。
`shared/live/user-tivi.txt` 是原先用户指定的**公开**订阅的离线快照，不是电视私有配置导出；
已于 2026-12-04 从原 GitHub 官方内容 API 直连核对，与公开文件逐字节一致：
SHA-256 `cd6661f82aebf2744f6d127252e7243b8b27f18a0c876b5b199c5a140a55e1c0`。
来源为 `RaycornM/TVbox-IPTV` 的 `Tivi.txt`，保留来源署名；
公开可读取不表示频道永久可用或已授予内容播放/再分发权。使用者须自行确认合法使用权。
