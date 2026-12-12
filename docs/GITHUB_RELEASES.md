# 独立维护版与 GitHub 发布

目标仓库：`xxing7788/Movie`（公开）。默认只构建和发布 TV APK，只更新 TV 正式/预览两份清单。手机端须另行明确要求，已有手机 Release 和更新清单原样保留。本文件描述发布约定，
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
- 首个独立发布版本为 Android TV `0.6.3 / 101`，mobile `0.6.3 / 102`。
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

清单优先直连 raw 地址；发生连接、读取超时等传输故障时，最多再通过同仓库
Contents API 读取这一个文件。严格验证路径、文件类型、Base64 编码和字节数。
拒绝、限流、非法重定向及语义错误不作为切换来源或绕过检查的理由。

APK 优先使用 canonical GitHub 下载地址；第二次有界尝试可通过同仓库 Release API
查找同一个 tag、平台和文件，核对发布状态、大小及已有 digest，再从官方 asset API 下载。
所有请求优先直连，不附 GitHub 令牌、账号 Cookie，也不使用第三方代理或原版镜像。
API 元数据限长，重定向仅允许 GitHub 官方资源主机；连接在等待响应头之前登记取消所有权。
续传检查 Content-Range，完成后校验体积、SHA-256、包名、版本、平台及现有签名。
安装由用户确认，不是静默安装。网络失败不影响现有版本。

接口约定依据 GitHub 官方 [Contents API](https://docs.github.com/en/rest/repos/contents#get-repository-content)
及 [Release assets API](https://docs.github.com/en/rest/releases/assets#get-a-release-asset)；
公开资源可匿名读取。接口可行性不等于完整 App 更新流程已经验收。

### 候选与正式构建

0.6.4 更新通路修复采用真实 TV 候选构建 `103`，TV 正式构建为 `105`。两次均须对应各自真实提交和同签名完整 APK。
相同 versionName 下，versionCode 仍必须单调递增；不能改清单伪装旧 APK 的版本，
不能安装夹具 APK 代替真正的更新闭环，也不能覆盖已发布的同 tag 资产。
源码里的预留版本号不是相应 Release 已发布或已验收的声明。

## TV 正式更新自动同步（0.6.22 起）

- 先合入源码，再由干净提交构建并签名。将标签 `android-tv-vX.Y.Z` 指向 APK 的实际源码提交。用 GitHub 网页或维护者的发布客户端建草稿，上传 `Movie-X.Y.Z-android-tv.apk` 及同名 `.sha256`，最后发布为正式版。不能复用已发布的版本码或替换包。
- 仓库 Actions 中的 **Publish verified TV update** 在正式发布时读取公开资产，验证大小、SHA-256、APK 签名、包名、TV 标记、版本、系统要求及源码身份。通过才把正式清单和旧 TV 默认读取的预览清单一起提交到 main；不覆盖更高的预览版本，不动手机清单。只上传源码、只保存草稿或发布预览版不会触发正式升级。
- 任务不接触签名密钥。工作流须启用、允许本仓库任务写入 main；并发冲突或校验失败时不强推。检查 Actions 结果，若发布时尚未上传完整、标签早于此工作流或使用自动化令牌未触发事件，在 main 手动运行同名工作流并填完整标签。也可用 `python scripts/sync_tv_release.py --tag android-tv-vX.Y.Z` 只读核对，加 `--write` 在本地生成相同清单。
- 新版默认读正式清单；旧版默认预览入口也可获得同一正式包。手动检查只提示高于本机版本码且兼容的更新。自动检查受应用设置与检查间隔约束；GitHub 缓存、网络或系统安装确认仍可能影响用户侧时效。

## 本地发布顺序

1. 审查 staged 内容和全部待推送历史；仅上传本仓库受维护源码，不上传诊断工作区。
   `scripts/repository_guard.py` 是已知模式检查，不能替代人工审查。
2. 提交源码，执行完整 `scripts/android_pipeline.py` 和独立完整重建比较；参见
   `ANDROID_OFFLINE_BUILD.md`、`MAINTAINED_BUILDS.md`。不得以旧包诊断凭据替代新包验证。
3. 用 `scripts/prepare_github_release.py` 从当前干净提交对应的严格构建结果准备
   TV APK、校验文件和 TV 更新 feed。该准备入口默认不读取或复制移动 APK；只有显式传入 `--include-mobile` 才追加。它不联网、不签名、不上传，也不操作电视。
4. 先上传对应 tag 的 APK 和 SHA-256，真实读取验证成功后再提交该端正式/预览清单。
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
