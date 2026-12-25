# 局域文件：HarmonyOS ARM64 预览版

这是独立的 DevEco Studio 工程。它与 Android、iOS 共享部分 Kotlin 源码，不是把 APK 包装成 HAP。使用鸿蒙原生 ArkUI、Scan Kit、Remote Communication Kit、Asset Store Kit 和系统文件选择器。不需要 Android 应用引擎或第三方模拟器。

## 当前范围

0.2.0 对齐 3.0 文件操作授权、下载审批、受限窗口与水印。仍是独立只读预览版，不代表完整 Android 传输能力。隐私窗口不能开启时拒绝显示相应列表。

- 单台服务器扫码配对，确认 HTTPS 地址、编辑本机名称、等待电脑批准、保存配对、移除本机配对。
- 自签名证书校验二维码提供的叶证书 SHA-256；公共证书和反向代理使用系统信任链。不回退 HTTP，不自动跟随重定向。临时分享码不是配对码。
- 共享目录和子目录、手动刷新、不分页或每页 20 / 50 / 100 项（默认 50，记住选择）、名称/时间/大小/类型排序。显示服务端返回的目录权限，当前版本只执行读取操作。
- 文本预览最多请求 16384 字符；点开图片使用 /api/view，按列表大小限制 16 MiB、解码最长边 1600 像素。未支持的文件仍能另存。
- 下载先写应用缓存，再检查文件大小，最后弹出系统保存窗口。需要足够空间容纳缓存和保存副本。大小一致不等于内容哈希一致。
- 尚无多服务器切换、后台同步、上传、重命名、删除、批量下载。不要把预览版当作正式版分发。

## 第一次构建（Windows）

1. 解压整个移动端开发包，进入含 gradlew.bat、shared、androidApp、iosApp、harmonyApp 的目录。不要单独移动 harmonyApp。
2. 使用 JDK 21，把 JAVA_HOME 设置为带 bin/javac.exe 的目录。安装 DevEco Studio 并准备 HarmonyOS SDK 26、Native 工具链。当前工程目标为 26.0.0，最低兼容配置为 API 20，只编译 arm64-v8a。最低系统版本未在真机实测。
3. 双击 harmonyApp/Build-Harmony.cmd。非默认安装位置可以在上一级 PowerShell 窗口运行：

   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File .\harmonyApp\Build-Harmony.ps1 -Studio "D:\Tools\DevEco Studio" -Jdk "D:\Tools\jdk-21"
   ```
4. 首次构建要联网下载 Gradle、CPF Kotlin/Native、LLVM、sysroot 和 Hvigor 依赖。脚本只在当前进程设置构建环境变量，结束时恢复。看到 BUILD SUCCESSFUL 后还应检查最后的 Unsigned HAP 和 SHA256。
5. 输出在 dist/LanFileServer-Harmony-arm64-debug-unsigned.hap。脚本会检查页面字节码、liblanbridge.so、liblanpolicy.so 和 libc++_shared.so 是否在包中。**未签名 HAP 不能直接安装**。

## 真机验证

1. 使用 DevEco Studio 打开 harmonyApp（不是 kotlin-check）。首次打开前先完成上一节构建，否则 CMake 找不到 Kotlin 库。
2. 连接已开启开发者模式和 USB 调试的鸿蒙 ARM64 测试机，手机上确认授权。用 DevEco 的设备选择器确认设备上线。APK、旧版 EMUI 设备或 x86 模拟器不能替代这一步。
3. 在项目签名配置中为 entry 选择自己的调试签名，按 IDE 提示完成账号登录和设备授权。示例包名 com.bcsdl.lanfile 如果与自己的配置不一致，在 AppScope/app.json5 中改成自己的包名。不要提交签名材料或包含本机密钥配置的 build-profile.json5。
4. 选择 entry 和已授权设备后运行。手机与服务器网络互通，在服务器管理页生成“设备配对二维码”，手机扫码核对服务器名称、地址和指纹后确认。在电脑批准，检查是否出现授权目录。
5. 建议依次验证：拒绝、过期、批准、重启恢复、翻页、打开中文/空格/加号文件、另存、取消保存、撤销授权。403 只提示无权访问；401 会清除本机配对。移除本机配对不会撤销服务器记录，正式停用设备须在服务器撤销。
6. 若提示证书不符，先独立核对电脑端证书是否更换；不要跳过校验。二维码只有 HTTP 时需在服务器开启 HTTPS 并重新生成。

## 维护与验证边界

- 原 Android/iOS Gradle 工程继续使用自己的 Kotlin 版本。鸿蒙用 kotlin-check 的独立 Gradle 工程及 CPF 2.2.21-1.3.0，直接编译 shared 下 LanModels、LanPairing、LanConnectionPolicy、LanApiException 四个源文件。参考 [华为 KMP 适配说明](https://developer.huawei.com/consumer/cn/blog/topic/03228093828012444)。
- kotlin-check/src/commonMain/kotlin/HarmonyProtocol.kt 实现鸿蒙的协议入口。entry/src/main/cpp/bridge.cpp 用 Node-API 连接 ArkTS 与 Kotlin/Native。entry/src/main/ets/data 负责网络与安全存储，pages/Index.ets 负责页面交互。
- 改动共享 Kotlin 后，重新运行 Build-Harmony.cmd 再运行 IDE。独立测试命令：从移动工程根目录运行 ` .\gradlew.bat -p harmonyApp/kotlin-check jvmTest `。JVM 测试不执行 ARM64 原生桥接、真实证书回调或系统选择器。
- 只打开发包：从移动工程根目录运行 `powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\New-Mobile-Packages.ps1 -DevOnly`。开发包不应包含签名、本机目录、SDK 缓存或二进制产物。
- 初次构建时适配编译器生成的 api.cpp 可能有警告，打包通过不能说明真机一定可用。发布前需要在目标设备检查原生库加载、配对、证书、预览和文件保存。
