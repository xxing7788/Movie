# Android 全功能离线构建

默认仅构建 TV APK，不下载、不安装电视、不删旧产物，不裁剪 TV 运行时。只有明确传入 `--include-mobile` 才追加手机 APK；TV-only 不编译手机专用 ARM64 JNI 或准备对应 Python 资源。`build_android.py` 现在遇到 QuickJS/CatPaw/CPython 编译失败会直接失败，不能把降级包标为全功能成功。

## 一次配置、本地与 CI 共用入口

在源码外准备本机 JSON（下列路径仅占位，替换为已有真实目录）：

```json
{
  "jdk": "C:/existing/jdk",
  "sdk": "C:/existing/android-build-tools",
  "ndk": "C:/existing/android-ndk-r28c",
  "dependencies_root": "C:/existing/dependency-source-root",
  "output": "C:/workspace/new-build-output",
  "keystore": "C:/private/existing-development.p12",
  "expected_signer_sha256": "PUBLIC_CERTIFICATE_SHA256",
  "baselines": {}
}
```

签名密码只通过本次进程环境 `MARCOMOVIE_KEY_PASSWORD` 注入，不写入配置、命令参数、源码或日志。不要上传配置/密钥/账号/用户订阅。每次用新的 `output`；已存在构建目录拒绝覆盖，失败证据保留。`baselines` 可填验证脚本已有的旧源码/ZIP选项；不填时只运行现有正向与内建对照，不宣称外部历史对照已执行。

```powershell
python -X utf8 scripts/android_pipeline.py --config C:/private/build.json --check-only
python -X utf8 scripts/android_pipeline.py --config C:/private/build-with-new-output.json
```

顺序：工程专项检查 → 全部固定输入离线预检 → Java/API23/DEX/业务回归 → 资源重新链接、JNI重新编译、重新生成资源Java类与DEX、签名 → APK内实际运行时字节检查。成功凭据是 `pipeline-validation.json` 与 `full/release-validation.json`，不是“目录里有一个APK”。签名失败、依赖损坏、编译失败、缺内核/Node/Python/DRPY、错误ABI或构建中源码变化都不产生最终成功凭据。

只需已验证代码后直接完整构建时，可使用 `scripts/build_full_android.py --help`，传入已有 `--verified`，仍会校验其源码/JAR/DEX和必需测试，不接受过期验证结果。

## 缓存与资源

`dependencies_root` 只读取已有 `tools/java-dependencies`、`tools/catpaw`、`tools/python-android`、`tools/android-35` 和 `android/tvbox-native`。NDK固定28.2.13676358，Java/原生上游输入各有固定摘要；NDK/JDK/SDK需由受信任本机工具安装提供。解压、JNI输出、AAR资源、类、DEX、临时文件和APK全部进入指定输出目录，不写入外部依赖缓存。源码树需包含 `android/source-resource-lock.json` 指定文件；其中26个PNG为从稳定APK恢复的有效PNG，并非声称找回了原始设计导出文件。

完整 TV 构建保留 ARM32 的 30 个原生库；显式构建的移动版保留既有双 ABI；64位Node能力文件必须匹配实际打包的Node/JNI/C++摘要。这里不宣称所有第三方原生库支持16KB页，也不把完整构建当作真实设备解码验收。

完整入口强制离线。底层准备脚本如需联网，必须显式设置本次进程 `MARCOMOVIE_BUILD_ONLINE=1`；使用禁用继承代理的请求级opener、有限超时与字节预算、完整校验后原子写入，不自动代理兜底。缺缓存应先按既有下载规则准备，不要通过关闭摘要校验解决。

## CI 边界

已提供仅手动触发、预置 `marcomovie-offline` 标签的Windows自托管工作流；不在PR中接触签名。管理员须先准备与工作流提交完全相同的干净工作树、工具与缓存，并设置 `MARCOMOVIE_CI_WORKTREE` / `MARCOMOVIE_CI_PYTHON` / `MARCOMOVIE_CI_CONFIG`；密码由受控runner环境注入。无自动checkout或下载，不上传任何产物。未配置/实际运行远端runner前，只能称“CI入口已提供、本地管道已验证”，不能称远端CI已通过。

安装与设备验收仍需另行明确窗口，入口本身从不调用ADB。

旧 `build_android_incremental.py` 现委托同一严格构建逻辑，不再隐藏复用dist旧包中的原生库。旧 `MARCOMOVIE_REUSE_RESOURCES=1` 会明确拒绝并指向已具备来源校验的 `build_verified_tv_update.py`，避免重复构建器绕过门槛。

额外产物门槛：直播频道文件必须来自当前 `shared/live/user-tivi.txt`；ELF的DT_NEEDED必须是可解析的同ABI库名或Android系统库，禁止电脑绝对路径。Python桥用库名链接；Python依赖和动态扩展ZIP固定元数据时间，避免构建时钟改变运行时版本戳。
