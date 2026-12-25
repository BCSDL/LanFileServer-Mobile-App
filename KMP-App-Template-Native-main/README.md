# LanFileServer Mobile

### 文件列表

可选择不分页或每页 20、50、100 项，选择保存在本机。安卓和苹果默认不分页，鸿蒙保留每页 50 项的默认值。开启分页后按服务端排序取当前页，返回上一级时恢复父目录的页码；切换排序或分页方式从第一页开始。

iPhone、iPad 的左上角可返回上一级，右上角可回到顶部。安卓侧滑返回和系统返回键均逐级返回，回到共享目录列表后再按返回才交给系统。翻页会清除当前多选，避免操作看不见的文件。

### 3.1.1 更新提醒（鸿蒙 0.2.1）

打开「版本更新」可手动检查、跳过本版、启用每天自动检查（默认关闭，应用启动或回前台时检查）。检查只读取版本信息，不静默安装。安卓与 iOS 默认读取本仓库的 GitHub 最新正式发布；鸿蒙独立跟踪 harmonyApp/updates.json。只推送代码不触发正式版提醒。iOS 自动续签不等于升级。

定制发行：将 HTTPS 清单地址填入「更新设置」并保存，留空恢复官方。使用系统信任的 TLS 证书、标准 443 端口，无重定向、查询串、账号或片段；发布页和清单应同域名。按平台或发行版分开维护，清单示例：
```json
{"version":"3.2.0","url":"https://downloads.example.org/mobile/releases"}
```
版本号使用三段十进制数。只在安装包可用后提高版本。自动检查不携带文件服务器身份信息。鸿蒙提供可复制的发布页地址，安装包需另行签名。

Kotlin Multiplatform native client for [LanFileServer](https://github.com/BCSDL/LanFileServer). [Download the Windows server](https://github.com/BCSDL/LanFileServer/releases).

The [HarmonyOS ARM64 client](harmonyApp/README.md) uses ArkUI and a native Kotlin protocol library.
It is currently a read-only preview build, with separate build and device-signing steps.

## 3.1 配对与预览

Android、iPhone 和 iPad 首选扫码配对。局域网自签名服务器升级到 3.1 后，也可以在管理页生成配对二维码，向 App 输入同页的地址（例如 192.168.137.1:5443）和 **8 位手动配对码**，直接按「提交配对」，再在电脑审批。不需要先按「检测」。手输码两分钟有效，最多五次验证，换码后旧码失效。请勿通过聊天发送配对码。公网或正式证书模式使用原有的 HTTPS 地址和安全码。

图片默认适配窗口，双击或双指缩放，恢复原比例后左右滑动可切换当前目录中有预览权限的图片。图片和视频支持全屏。播放仍按移动设备的解码能力决定，视频封面缺失不代表不能播放。

## 3.0 原文件访问

预览直接读取经过授权的原文件。服务端不再转换图片、转码或生成 HLS。本机无法解码时，仅有下载权限才能另存。Android 用本机图片解码器与 PDF 渲染器，iOS 使用 PDFKit、系统图片解码和 Quick Look。移动端均不修改原件。

- Android：DOCX、XLSX、PPTX、ODT、ODS、ODP 可提取有限正文（最多 8 MiB XML、100 个工作表或幻灯片、12 万字符）。不重算公式、不运行宏，不保证原始排版；旧 DOC/XLS/PPT 和复杂版式需兼容办公应用。系统预览属于导出副本，要求下载权限并遵守审批，屏幕受保护时不外发。音视频可切换优先本机软件解码，是否可用取决于本机编解码器。
- iOS：AVPlayer 负责解码；Quick Look 视系统支持范围预览办公文件。禁止下载、要求审批或屏幕保护时，不向 Quick Look 交付办公文件。检测到录屏或进入后台会遮挡受保护页面，但无法保证拦截系统截图。
- 受限角色只列目录；下载需管理员在本机批准。等待最多 5 分钟，批准只适用于指定设备和当前文件版本。严格限制场景不要启用原件预览或另行签发临时链接。

在下载位置中选择系统授权目录或恢复默认。Android 默认使用系统下载目录下的 LanFileServer；在苹果「文件」中，iPad 选「我的 iPad」，iPhone 选「我的 iPhone」，然后进入 LanFileServer → LanFileServer。选择目录不移动旧文件。目录被移除、授权失效时请重新选择。

删除下载副本时，Android 打开「传输队列」，iPhone / iPad 在下载完成提示或「下载 → 更多」中点「删除本地副本」，核对文件名和位置后再确认。「移除记录」「清空记录」不删除文件。已移动、被修改或无法验证的副本请在系统「文件」中搜索文件名。下载到云同步文件夹时，删除可能同步到其他设备。此操作不请求删除服务器原件。

横屏可用宽度至少为 900 pt/dp 时，左边是设置，右边是文件，两侧分别滚动。下载完成后的「打开」直接预览本地文件，「分享」单独唤起系统分享面板。

3.0 以后的服务端不生成缩略图。Android 与苹果 3.1 在有预览权且服务端支持校验范围读取时，按需读取最大 16 MiB 的压缩图片，本地降采样。单张大图可能需要传输整个原件。缩略图仅保存在内存；在非受保护目录预取下一张不超过 6 MiB 的图片封面。视频封面尝试多个时间点，最多读取 8 MiB。超限或解码失败时仍可点文件名预览。

## 音视频预览（1.8.0）

点文件名在线播放。iOS 使用 AVFoundation，Android 使用 Media3。媒体请求只访问已配对的 HTTPS 文件接口，不向外部播放器转交地址或凭据。视频拖动依赖服务器保留 Range、Content-Range、ETag 和 206 响应，反向代理不要把分段改成完整下载。播放卡住时先看错误提示：证书问题请核对电脑身份；403 由管理员确认共享范围；文件变化后刷新目录；解码失败可下载原件，再用本地播放器打开。

识别扩展名不代表设备可以解码，服务端不做转码。华为 LYA-AL10 测试样片中，H.264 的 MP4/MOV/MKV/3GP、VP8 WebM、MPEG-4 AVI 和 MP3、M4A、AAC、WAV、FLAC、Ogg Vorbis、Opus 通过播放与跳转；AIFF 未能解码。裸 AAC 跳转为近似定位。播放列表不会作为媒体文件打开。

回归测试：电脑准备 Node、OpenSSL 和 FFmpeg，运行 `node scripts/media-fixtures.mjs`，它只在 127.0.0.1:19847 提供生成的无声样片、测试证书和测试凭据，不使用已部署的服务。安装下文的独立测试包后，在仅连接测试机且端口未占用时执行 `adb -d reverse tcp:19847 tcp:19847`，再执行 `adb -d shell am instrument -w -e media true -e testTlsPin <READY后的测试指纹> com.jetbrains.kmpapp.queuecheck.test/com.jetbrains.kmpapp.downloads.QueueCheckRunner`。检查每种格式和错误响应的结果。结束后 `adb -d reverse --remove tcp:19847`、卸载两个独立测试包，停止样片服务。iOS CI 在 macOS 上使用同一份 Swift 读取器、AVFoundation 和样片进行解码与请求拒绝测试，不能替代 iPhone 真机检查。

## Android 传输队列与文件夹上传

Android 1.6.0 配合服务端 2.0.0-preview.8：队列中的编号就是电脑管理页「传输监控」里的编号。可按编号片段或文件名搜索。暂停、重试、断线续传沿用原编号；重新新建任务会获得新编号。手机记录尝试次数、最近异常和完成时间，最近 500 个已完成任务可回看。点击「查询电脑端记录」可对照服务器实际收发的字节和近期事件。本机无法联网时仍能看手机记录，结果回报失败不影响文件，下次手动查询可补报。

电脑「已发送」和手机「已保存」是两次不同的确认。下载缓存校验、分块上传、ZIP 下载沿用原规则；ZIP 中断后整包重下，不把上一次包的字节叠加。空目录创建不产生文件传输记录。

从 1.5.0 起，Android 以 Android Keystore 中的 AES-GCM 密钥加密本机配对记录，密文不参加备份。同机覆盖升级会先验证加密副本，再清掉旧设置中的配对列表；普通设置、传输任务不含长期令牌。历史 HTTP 配对不再连接，需要重新扫码；已保存的 HTTPS 配对不用重新批准。清除应用数据或换机后须重新配对。旧版本已生成的系统备份无法由新 APK 远程擦除；凭据曾离开受控设备的，应在管理页撤销旧授权。

长期配对、审批、目录、预览、上传、下载和事件均使用 HTTPS，不回退明文。自签名用配对二维码核对证书；正式域名用系统信任链。手动输入 IP 不带端口时默认 5443；显式 HTTPS 域名 URL 不带端口时默认 443。给客户的临时分享继续在系统浏览器通过局域网 HTTP 打开。服务端建议升级至 2.0.0-preview.7，让旧客户端也不能用明文提交配对或访问授权接口。

### 队列检查点基准（2026-12-11）

华为 LYA-AL10，独立 Debug 包。1 个模拟大文件与 1,000 个待传小文件入队；预热 5 次，连续保存 64 个不同的 4 MiB 检查点，最后重新打开队列确认偏移。记录每次同步更新的单调时钟耗时，以及 Android 测试进程 /proc/self/io 的 write_bytes 差值（不是闪存硬件写入量）。不传真实文件，不测网络吞吐或 UI 掉帧。

| 同机实现 | 中位数 | P95 | 最大值 | 64 次累计进程写入 |
| --- | ---: | ---: | ---: | ---: |
| 旧版 AtomicFile 整表 JSON | 5.49 ms | 8.28 ms | 8.69 ms | 10,780,672 B |
| SQLite 单项更新，首次复测 | 0.51 ms | 0.68 ms | 2.95 ms | 868,352 B |
| SQLite 单项更新，最终独立包复测 | 0.52 ms | 1.97 ms | 4.90 ms | 868,352 B |

用下方独立包测试命令复测，输出中的 medianUs、p95Us、maxUs 单位是微秒。设备负载会影响耗时。旧版可用本轮修改前的移动开发包与相同 benchmark 方法对照；不要用正式配对设备的数据构建基准。

从 1.4.0 开始，在“传输队列”选择上传或下载，再选择状态。点“批量操作”可看到这次实际可以暂停、继续或重试的数量。例如只需重试失败的上传时，选择“上传”和“失败”再点“重试失败项”。“清除已完成”也遵循当前筛选，只移除记录，不删除文件。这些操作只影响本手机，不影响其他客户端。

维护者可用 `gradlew.bat -PisolatedQueueCheck=true :androidApp:assembleDebug :androidApp:assembleDebugAndroidTest` 构建包名带 `.queuecheck` 的独立真机回归包及测试 APK。两者仅装在获准的测试设备，用 `adb shell am instrument -w com.jetbrains.kmpapp.queuecheck.test/com.jetbrains.kmpapp.downloads.QueueCheckRunner` 执行，输出应为 PASS，再卸载这两个测试包。测试使用生成的数据，不读取手机文件。

更新服务端至 2.0.0-preview.5 后，在可写共享目录点“上传文件夹”，用系统选择器选定源目录。它会保留顶层目录、嵌套结构和空目录；仅处理选中的文档树。每批最多 2000 个子项目、64 层，超出请分别选择较小的目录。不能读取、不支持的文件名、目录循环或同一目录下大小写冲突时，扫描会停止，不提交半份列表。

右上角“传输队列”可选择 1 至 4 个并发任务，默认 2；上传和下载各自共享本机一个带宽预算，默认不限速，可选 256 KiB/s 至 50 MiB/s。设置自动保存。调低并发不会中断已开始的任务；调低带宽对后续数据块生效。哈希、磁盘操作、通知和协议头不计入限速。

可单独暂停或继续其中一个文件。服务器空间不足时释放空间再点重试。同名目录合并，同名文件不覆盖。不支持新目录接口的服务器仍可使用单文件上传（需要 2.0.0-preview.4）。后台通知与打开队列的行为不变。

## Android 上传与传输队列（1.2.0）

先将 Windows 或跨平台服务端升级到 2.0.0-preview.4，再安装 APK。进入可写的共享目录，点“上传文件”选择一个或多个文件。右上角“传输队列”合并展示上传与下载，可暂停、继续、取消或重试。队列按顺序执行，网络错误最多自动重试三次；通知权限关闭时仍可在应用内查看。只读权限不允许上传。

上传前先在手机本地顺序读取文件计算 SHA-256，未预先复制整份文件。接下来按最多 4 MiB 一块上传。恢复时向服务端重新确认偏移，不会把半个文件展示在目录中。校验需要时间，特别是大文件和云端文档。请保留源文件及系统选择器读取授权；提供方不支持持久授权、文件移动或内容变化时，取消原任务后重新选择。若目标同名，请先重命名，分块上传不覆盖已有文件。旧服务器不支持此上传协议，应用不会自动回退成可能覆盖文件的旧上传。

状态记录位于应用私有 noBackupFilesDir/transfers，恢复使用当前配对；不会持久化第二份配对令牌。主动取消会尝试清理服务端片段，取消无法撤销已经成功提交的文件。断网时残留任务由服务端按 24 小时未活动规则清理，清理后继续会重新上传。

## Android 下载队列（1.1.0）

在文件菜单下载，或多选后选择普通下载、另存为目录或 ZIP。点右上角“下载队列”管理任务。普通多选按顺序逐个下载，文件夹需要 ZIP。动态 ZIP 没有固定字节版本，暂停后继续会重新打包。

默认保存到 Download/LanFileServer，另存为由系统选择器指定。先下载到应用私有目录，再复制到目标位置，请预留约两份文件的空间。取消会清理缓存片段；清除已完成记录不会删除已保存的文件。系统选择器预建的空文档可能需要自行清理。

断网后最多自动重试三次，仍失败可手动重试。后台被系统中断后 WorkManager 可重新调度，手动强行停止后需重新打开应用。若关闭了通知权限，请在应用内查看。重新打开应用后仍需原配对及目录读取权限。普通文件仅在服务端提供相同的版本标识和正确的字节范围时续传。传输代码和测试分别位于 androidApp 的 main 与 test 下的 downloads 目录。

## Windows 上获取 iPhone / iPad 测试包

1. 在 [iOS unsigned IPA](https://github.com/BCSDL/LanFileServer-Mobile-App/actions/workflows/build-ios-ipa.yml) 点击 **Run workflow**，选择 `main`。需要仓库写入权限。平时推送触发的 **iOS CI** 检查的是模拟器，不能用来安装真机。
2. 等待任务成功。Windows 上先安装并登录 GitHub CLI，然后双击本目录的 `LanFileServer-iOS.Download.cmd`，它会下载主干最新一次手动构建并核对 SHA-256，保存到 `dist\ios\运行编号\`。如果新任务失败，不会悄悄换成旧包。也可以在该次运行的 Artifacts 下载 ZIP 并解压。云端保留 7 天。
3. 用 USB 连接自己的测试设备（iOS/iPadOS 16 或更新版本），在设备上确认信任。在 [Sidelight](https://github.com/second-light/Sidelight) 选择对应设备，拖入 `LanFileServer-iOS-unsigned.ipa`，在本机完成签名并安装。按设备提示启用开发者模式。此包未由 Apple 签名，不可直接安装。不要把 Apple 密码、验证码、证书或设备配对文件传到仓库。
4. 手机和服务器连同一局域网。电脑管理页生成设备配对二维码，App 扫码后提交，管理员核对设备后批准。允许相机及本地网络访问，用不含隐私的测试文件验证浏览、下载和重启后免扫码。访客临时取件码用系统相机打开。
5. 升级时沿用测试账号及相同的签名后 Bundle ID，覆盖安装后检查原配对。自动续签不会替你下载新版；新版要重新执行以上打包、下载和安装步骤。

## Android and iOS Features

- Pair with desktop or portable LanFileServer by QR code or pairing code.
- Support LAN six-digit pairing codes and case-sensitive high-entropy public pairing codes.
- Pin self-signed LAN certificates, while public CA and reverse-proxy deployments use the system certificate chain without HTTP downgrade.
- React to token revocation, expiry, and client or shared-root permission changes.
- Poll pairing approval automatically after submitting a pairing request.
- Auto-refresh the current file list so server-side folder and file changes appear in the app.
- Browse shared roots and folders.
- Sort directory entries by name, modified time, size, or type in ascending or descending order.
- Text previews use /api/preview/text; other full previews use the authenticated original stream.
- Show lightweight thumbnails or text snippets for previewable files.
- Stream uploads from the Android or iOS system file picker without loading the whole file into memory.
- Rename files and folders, or delete one/many selected entries with confirmation.
- Download files to an easy-to-find default location.
- Save or export single and selected files to a user-chosen location on Android and iOS.
- Batch select, batch download, and batch save files.
- Render PDFs locally and apply device policy before handing files to other viewers.
- Light, dark, and system theme modes.

## Build

```powershell
.\gradlew.bat :androidApp:assembleDebug --no-daemon
```

The debug APK is generated at:

```text
androidApp\build\outputs\apk\debug\androidApp-debug.apk
```

Run `LanFileServer-Mobile.Package.cmd` to create the signed release APK and clean development package under `dist/`.

Release history and server compatibility notes are maintained in [CHANGELOG.md](CHANGELOG.md).
