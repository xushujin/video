# 轻影 · 本地视频播放器

原生 Android 播放器，Kotlin + Jetpack Compose，**零第三方 UI 库、零 DI 框架**。
只做一件事：把你手机里本地的视频，按文件夹列出来、舒服地播掉。

- 版本 **v1.20.0**（`versionCode = 27`，`versionName = "1.20.0"`，tag `v1.20.0`）
- 包名 `com.azhan.qingying` ｜ minSdk 26（Android 8.0）｜ targetSdk 37
- 31 个 Kotlin 文件 + 一个 Java 的 FFmpeg 扩展模块（约 730 行）
- release APK 约 **6.9 MB**（其中 FFmpeg 软解库占大头，见「许可证」一节）

---

## 一、功能清单

### 1. 添加目录 → 按文件夹名建列表

- 通过系统文件选择器（SAF）选择目录，**不需要申请任何存储权限**
- 列表分组名 = 文件夹名；一个目录 = 一个分组（点分组头展开 / 收起，默认折叠）
- 递归扫描子目录（最深 8 层，最多 3000 个文件），跳过隐藏目录与隐藏文件
- 支持格式（21 种，见 `VideoScanner.VIDEO_EXTENSIONS`）：**mp4 / m4v / mkv / webm / avi /
  mov / flv / ts / m2ts / mts / 3gp / 3g2 / wmv / asf / rmvb / rm / mpg / mpeg / vob /
  ogv / f4v**（能否真播以设备解码器为准）
- 组内按**文件名自然序**排列：`第2集` 排在 `第10集` 前面，不是字典序
- 重复添加同一目录不会建第二条记录，直接重扫
- 重扫会保留已探测的时长与分辨率，不会每次都重来一遍
- 展开分组时后台补时长 / 分辨率（分批落盘），**不放在扫描阶段** ——
  上千个视频逐个开 `MediaMetadataRetriever` 会让「添加目录」卡住
- 顶部「继续观看」按最近播放时间倒序，只列看到一半的（超过 5 秒且没到末尾 15 秒）
- **文件搜索**：顶栏放大镜进入，跨全部已添加文件夹按「文件名 / 子目录」匹配
  （忽略大小写），命中的那段在标题里高亮；每条结果标出所属文件夹，
  点开仍以该文件夹为播放队列，所以照样自动连播下一集
  - 不匹配文件夹名 —— 搜的是**列表里的文件**，不是分组
  - 纯内存过滤（上限 3000 个文件），不加防抖，敲一个字就出结果
  - 搜索时按系统返回键先退出搜索，不会直接退出应用
- 缩略图：API 29+ 走系统 `ContentResolver.loadThumbnail`（自动降采样），
  API 26–28 退回 `MediaMetadataRetriever.getFrameAtTime(1 秒)`（第 0 帧常是黑场）；
  内存 LRU（16 MB），不落盘

### 2. 后台播放音频

播放器（ExoPlayer）跑在 `MediaSessionService` 里，**不是**跑在 Activity 里。
所以切后台、息屏、甚至 Activity 被销毁，解码都不会断。

更进一步：离开播放页或切后台时，会**摘掉 Surface 并禁用视频轨道**
（`TrackSelectionParameters.Builder.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)`），
ExoPlayer 只解音频 —— 既省电，也不会出现「Surface 被销毁了播放器还往上画」的崩溃。
回到前台 / 回到播放页时自动恢复画面，播放位置不会断。

- media3 自动挂前台通知（播放 / 暂停 / 上一集 / 下一集），不需要手写 Notification。
  **刻意不申请** Android 13+ 的通知权限 —— 该权限只决定通知「是否可见」，
  不决定前台服务能否运行，所以不影响后台播放，只是通知栏里没有控件。
  既然不影响功能，就不弹那个权限框；想要通知控件的用户在系统设置里手动打开即可
- 音频焦点、拔耳机自动暂停（`ExoPlayer.Builder.setHandleAudioBecomingNoisy(true)`）、
  `setWakeMode(C.WAKE_MODE_LOCAL)` 都已开
- 从最近任务划掉 App 时：**正在播就继续播**，没在播才收工
- 首页底部常驻一条迷你播放条，标注当前是「正在播放」还是「后台播放音频中」

### 3. 倒计时退出

播放页右上角随时可开，三种起算方式：

| 方式 | 行为 |
|---|---|
| **预设档位** | 5 / 10 / 15 / 30 / 45 / 60 / 90 / 120 分钟，一格一档 |
| **自定义** | 输入任意分钟数（1–600），回车或点「开始」即生效 |
| **播完当前视频后** | 跟着当前视频走，播完即触发（区分「自然播完」与「手动选集」） |

到点后的动作可选：

- **退出应用**（默认）—— 先暂停播放，再 `finishAndRemoveTask()` 连最近任务一起关掉，
  不会留下「退出了但还在后台响」的进程
- **仅暂停** —— 只停声音，界面留在原地

计时器挂在 Application 级作用域上，切后台、息屏、离开播放页都照常走。
顶栏胶囊实时显示剩余 `mm:ss`，一眼可见。

### 4. 片段循环（A-B 重复播放）

想反复看同一段（练听力、对动作、听副歌）时，不用手动拖进度条。

- 播放页控件里一行小键：**设 A** / **设 B**，播到起点点 A、到终点点 B，
  两点齐了立刻开始循环；循环生效后再出现 **循环中**（可临时关掉、A/B 保留）与 **清除**
- 只点「设 B」也行 —— A 默认取 0，也就是「从开头循环到这里」
- 进度条下面会多出一条 **A-B 区间条**，标出正在循环的那一段；顶栏胶囊显示「循环中」
- 顶栏的 **A-B 胶囊**打开面板：两个时间点（点一下跳过去）、循环开关、清除。
  竖屏横屏都能用 —— 横屏没地方塞标记键，就从面板里设
- 循环只对**当前视频**有效，切到下一集自动清除；A/B 不写入播放记录
- 实现是 50ms 轮询位置、越过 B 点就 `seekTo(A)`：ExoPlayer 没有「到达某位置」的回调，
  而循环区间是临时状态，不值得为它重建 `ClippingConfiguration`。代价是每圈可能
  过冲几十毫秒
- B 点距结尾不足 300ms 时自动往前让一点：否则播放器先走到 `STATE_ENDED` 自动切下一集，
  循环会断在半路上

### 5. 播放

- 整张列表当播放队列，自动连播；上一集 / 下一集 / 快进快退 15 秒
- 进度条可拖动，倍速 0.5x–3x（7 档），默认倍速可在设置里改
- **播放进度记忆**：按视频单独记，退出、重进都能续播（设置里可关自动续播）
- 进度回写有防抖（停顿 800ms 才落盘），播放中每 5 秒回写一次
- 画面按视频真实宽高比做 letterbox，处理了非方形像素（老 DVD 转码）与旋转元数据
- 解不了的文件给出明确错误（含错误码名），不会静默黑屏
- **横竖屏都支持**：竖屏竖排控件；横屏自动切**沉浸式**（隐藏状态栏/导航栏）+ 单行紧凑控件。
  横屏纵向只有 300–400dp，照竖屏堆四行控件会把画面挤掉一大半，所以横屏是独立布局
- **手动横屏切换**：进度条右侧（横屏时在右下角）一个全屏键，直接给 Activity 设
  `requestedOrientation` —— 系统「自动旋转」关着也能一键进/出横屏。
  离开播放页会把方向交还系统，不会把列表页也锁在横屏
- **音轨解不了时分级降级**：先切**音频软解**重试一次（厂商硬解实现有问题时，系统自带的
  C2 软解往往能解），软解也失败才关掉音频轨、回到原位置继续放画面，并提示一次「已静音播放」。
  只对当前视频生效，切到别的视频会交还硬解、并重新打开音频轨
- **系统没有的音轨也能放**：内置自己编的 FFmpeg（LGPL），覆盖 AC3 / EAC3 / DTS / TrueHD /
  **MP2** / AAC / MP3 / FLAC / Opus / Vorbis / ALAC。音频统一走软解，视频仍由硬件解码；
  只编音频解码器，APK 因此比用现成 AAR 时还小
- **静默失败的兜底**：还有一类文件根本不报错 —— ExoPlayer 直接把解不了的音轨排除掉，
  画面正常、全程无声。READY 时会检查「有音轨但一条都没选中」，弹出带编码名的提示
  （如「音轨（AC3）本机解不了」），这样至少知道该换音轨还是该转码
- **全屏手势**：左半边上下滑调音量，右半边上下滑调亮度，屏幕中央浮出百分比，
  停手 900ms 自动消失。亮度只改**当前窗口**（`Window.screenBrightness`），
  不需要 `WRITE_SETTINGS`，离开播放页自动交还系统；音量走 `AudioManager` 的音乐流
- **左右滑快进快退**：在画面上横向拖动，**拖动过程中画面就跟着跳**（节流 180ms 一次），
  抬手再补一次精确位置。**不显示中央浮层** —— 进度提示会挡住画面，位置变化本身已经够直观。
  节流是必须的：每一帧都 seek 会让解码器反复 flush + 走 MediaSession 的 IPC，反而卡成幻灯片
- **多音轨切换**：MKV / AVI 里有多条音轨（国配 / 原声 / 评论）时，顶栏出现「音轨」按钮，
  面板里列出每条轨的编码、声道数、码率，可以选「自动（默认）」或指定某一条；
  换到下一个文件时 override 自动清掉，不会指到不存在的轨道
- **全屏锁定**：横屏顶栏有锁按钮。锁定后**所有触摸都不响应**（音量 / 亮度 / 进度 / 显隐控件），
  只留左下角一个「已锁定」胶囊，点它解锁；转回竖屏会自动解锁
- **幅度可配**：设置 → 播放 → 滑动快进幅度，整屏对应 **30 秒 / 1 / 2 / 5 分钟**（默认 2 分钟）；
  短片仍按片长收缩，不会一划就到底
- 上下滑与左右滑按**轴向分流**：横向位移先超过 touch slop 就是调进度，
  纵向先超过就是调音量/亮度，互不干扰
- **错误提示分类**：区分「音频解码失败 / 视频解码失败 / 容器不支持 / 文件读不到」，
  每种给出对应建议（转码 / 重新扫描 / 重启），原始错误码用小字放在下面，不占主视线

### 6. 防熄屏

需求本身是矛盾的：看视频时不能灭屏，只听声音时又必须允许灭屏（否则亮一整夜）。

分界线放在「**播放页是否在前台**」：

| 状态 | 行为 |
|---|---|
| 播放页在前台 | 加 `FLAG_KEEP_SCREEN_ON`，屏幕常亮 |
| 切后台 / 离开播放页 / 息屏 | 清掉该 flag，交还系统正常熄屏 |

后台时画面已经摘掉、视频轨道也关了（见上一节），剩下的就是纯音频，
本来就不需要屏幕陪着亮。用 Window flag 实现，**防熄屏本身不需要 WAKE_LOCK** ——
清单里那条 `WAKE_LOCK` 是给 ExoPlayer 后台解码用的（`setWakeMode(C.WAKE_MODE_LOCAL)`）。

### 7. 外观

- 拟态（Neumorphism）风格，与同系列项目一致
- 外壳（列表 / 设置）**默认浅色**，可在设置里切深色，选择会被记住
- **播放页恒为近黑**，不受上面那项影响 ——
  内容页不该被导航页的配色污染，画面边缘也不该出现一圈亮框
- 启动窗口背景跟随浅色外壳（`windowBackground = #EDEFF3`），避免启动瞬间闪一下深色
- 自适应图标是一块**哑光圆盘 + 凹陷播放三角**，单光源（左上）：
  圆盘 `#FAFCFE → #DEE4EE`、三角反向渐变 `#AEB9CA → #D3DBE8`（凹坑远壁迎光），
  外面只有一圈极淡的光晕与投影，没有描边、没有第二光源

### 8. 在线更新

- 设置 → 关于 → 「检查更新」：读 GitHub Releases 的最新 tag，与 `versionName` 比，
  有新版就列出更新说明和「下载并安装」
- 下载交给系统 `DownloadManager`（通知栏有进度），**设置页里也有进度条和百分比**：
  每 400ms 查一次 `COLUMN_BYTES_DOWNLOADED_SO_FAR` / `COLUMN_TOTAL_SIZE_BYTES`，
  总大小未知时退回纯文案；完成后用 `FileProvider` 交给系统安装器
- 第一次安装需要允许「安装未知应用」，应用会把你引导到对应的系统设置页
- **只在点按钮时联网**：启动不检查、后台不轮询。也没有引 OkHttp / Retrofit ——
  一个 `HttpURLConnection` + `org.json` 就够了
- 安装来源是 F-Droid 时按钮会拦住并提示改用 F-Droid 更新：两边签名不同，
  直接装必然 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`
- 每个结束态都留了出口：已是最新 / 检查失败 / 被系统拦住，都能直接再点一次，
  不需要重启应用（v1.8.2 修的就是这个 —— 之前检查成功后按钮会消失）

### 9. 文件加密（列表锁定 + 文件级加密，相互独立）

> **v1.19.0 起启用全新的 `QYENC003` 容器，不再兼容任何旧密文格式**（`QYVENC01` / `QYENC002`、
> `.venc.meta` sidecar、旧版列表级加密迁移全部移除）。升级后首次启动会一次性重置旧的列表密码 /
> 锁定态，并把读不了的旧加密条目从列表里移除；旧密文文件不会被删除，仍隐藏在原目录中。
> 需要重新设置列表密码再加密。

- **三个概念严格区分**：
  - **设置密码**：给列表设一个密码（至少 4 位，双栏确认，设一次后不可更改）；密码本身不保存、无法找回；
    **设置完成后列表立即锁定**，之后每次启动应用都默认处于锁定态，进入列表需要输入密码
  - **锁定列表**：锁定的是**列表**本身（内容隐藏，需输入列表密码解锁），不会去加密文件；
    **锁定操作只针对列表**，文件本身没有「锁定」操作
  - **加密文件**：加密的是**文件**本身（「加密此文件」或「加密列表全部文件」），把明文改写成隐藏随机名
    `.venc` 密文并删除原明文；列表设过密码时直接免密执行
  - **去掉锁定密码**：分组菜单「去掉锁定密码…」可取消列表锁定并删除列表密码信息；
    已加密文件不受影响（各自头部仍保留原密码参数，解锁/解除加密仍用原密码），想继续免密加密需重新设置密码
- **加密免密**：列表设过密码并解锁后，「加密此文件」「加密列表全部文件」直接执行、不再弹密码框；
  只有解锁列表 / 解锁播放 / 解除加密时才需要输入列表密码
- **锁定列表**：菜单「锁定列表」与列表头锁图标都可一键锁定；只把列表置为已锁定并清掉本会话所有文件密钥
  （播放立即失效），锁定后内容隐藏、不参与搜索与继续观看；解锁列表时输入一次密码，
  列表及其中的加密文件都会一并用这个密码解锁
- **加密粒度是单个视频文件**：每个文件有独立随机 fileKey，单文件的加密 / 解锁 / 删除互不影响；
  删除加密文件不需要解密（直接删密文即可）；文件只有加解密两种状态与操作，没有锁定操作
- **全新自描述容器 `QYENC003`**（`security/PlaylistCrypto.kt`）：
  ```
  magic "QYENC003"(8B) + version(1B) + kdf(1B) + iterations(4B) + salt(16B) + fileId(16B)
  + wrappedLen(2B) + wrappedKey = AES-GCM(KEK, fileKey)      AAD = 头部前 46 字节
  + metaLen(4B) + metaBlob = AES-GCM(metaKey, metaJson)       AAD = 头部前 46 字节 + wrappedKey
  + AES-256-CTR(bodyKey, ctrIv) 视频密文（长度与明文相同）
  ```
  - 密钥层次：`密码 → PBKDF2-HMAC-SHA256(salt, iterations) → KEK`；每个文件随机 32 字节 `fileKey`，
    被 KEK 包裹后写进文件头；再从 `fileKey` 用 HMAC-SHA256 按标签派生 `metaKey` / `bodyKey`，
    避免同一把密钥跨 GCM 与 CTR 复用
  - **完全自描述**：salt / iterations / wrappedKey / 加密元数据（原文件名、相对路径、大小、
    时长分辨率、正文 CTR 初始计数器）都在密文内。只要记得密码，任何时候（清数据 / 重装 / 换机）
    重新添加目录、扫描到 `.venc` 就会生成「待解锁」占位条目，输入密码即可解锁并还原原名 / 播放
  - **头部被认证**：salt / iterations / fileId 参与 wrappedKey 的 GCM AAD，wrappedKey 又作为
    元数据的 AAD；篡改头部任意字节都会在解包 / 解元数据时失败，不会解出错误明文
  - **只认一种格式**：魔数严格等于 `QYENC003` 的才是有效密文，其余一律拒绝
- **自愈**：输入正确密码解开任意密文时，如果列表密码信息缺失（重装 / 清数据）或设备密钥包裹失效，
  会自动用这次派生的盐与 KEK 重建 `folderLock` / 重新用设备主密钥包裹 `kekEnvelope`，之后免密加密继续可用
- **解密性能**：AES-CTR 正文 64KB 手动缓冲循环（不用内部缓冲很小的 `CipherInputStream`），
  加 256KB 文件流缓冲；批量解除加密时清单在所有文件完成后只落盘一次、同盐值只跑一次 PBKDF2
- **状态用图标 + 高亮色直观表达，不带文字标签，点图标直接操作**：
  - 列表头：强调色实心锁 = 列表已锁定（点击解锁）；灰底开锁 = 未锁定（点击锁定，未设密码会先引导设置密码）
  - 文件行：强调色实心锁 = 已加密（点击解除加密）；灰底开锁 = 未加密（点击加密）
  - 加密文件缩略图左上角保留锁角标
- 播放加密视频时通过 `EncryptedVideoDataSource` 边读边解密：AES-CTR 支持按字节随机定位，
  拖动进度不用整部解密、不产生明文缓存
- **重扫以磁盘为准**：清单里的加密条目只有在对应 `.venc` 仍在（或还能读出合法文件头）时才保留；
  新发现的 `QYENC003` 密文自动生成待解锁占位条目；分组里还有加密文件时不允许移除分组
- 说明：文件是真正加密写回的，请务必记住密码；忘记密码将无法恢复加密的视频文件

---

## 二、工程结构

```
video/
├── settings.gradle.kts / build.gradle.kts / gradle.properties
├── gradle/libs.versions.toml           # 版本集中管理
├── gradlew / gradlew.bat / gradle/wrapper/
├── .github/workflows/build-apk.yml     # tag 触发构建 + 挂 Release
├── fdroid/                             # F-Droid 收录材料（需提交到 fdroiddata）
├── lib-decoder-ffmpeg/                 # 自编 FFmpeg 的 media3 扩展（Java + 预编译 .so）
│   ├── src/main/java/…/ffmpeg/         # FfmpegAudioRenderer 等 4 个类（取自 media3 1.11.1）
│   ├── src/main/jniLibs/<abi>/         # libffmpegJNI.so（arm64-v8a / armeabi-v7a）
│   └── tools/build_ffmpeg.sh           # 重新编 FFmpeg + JNI 的脚本（需要 NDK）
└── app/src/main/
    ├── AndroidManifest.xml
    ├── res/                            # 主题 + 自适应图标（纯矢量，无二进制图）
    └── java/com/azhan/qingying/
        ├── QingYingApp.kt              # 手写依赖容器（唯一的"注入"处）
        ├── MainActivity.kt             # 收口倒计时退出信号
        ├── data/
        │   ├── Models.kt               # VideoItem / VideoFolder（含列表密码 FileLock）/ PlayProgress / AppPrefs
        │   ├── VideoStore.kt           # DataStore + JSON（folders / progress / prefs 三个 key）
        │   ├── VideoScanner.kt         # SAF 递归扫描 + 时长分辨率探测
        │   ├── LibraryRepository.kt    # 分组管理 / 扫描编排 / 播放进度 / 文件级加解密 / 删除文件
        │   ├── ThumbnailLoader.kt      # 缩略图取帧 + 内存 LRU
        │   └── UpdateController.kt     # 检查更新 / 下载 / 调起安装器
        ├── security/
        │   ├── PlaylistCrypto.kt       # AES-256-CTR 文件加密 / AES-256-GCM 密钥包裹 / PBKDF2
        │   ├── DeviceKeyStore.kt       # AndroidKeyStore 主密钥：包裹列表 KEK，使加密免密、解密仍需密码
        │   ├── EncryptionSession.kt    # 内存会话：按文件保存已解锁的密钥，不落盘
        │   └── EncryptedVideoDataSource.kt # 播放加密视频的流式解密数据源（随机定位，不落明文）
        ├── player/
        │   ├── PlaybackService.kt      # MediaSessionService（后台播放的载体）
        │   ├── PlaybackController.kt   # MediaController 封装 → Compose state
        │   ├── DecoderSelector.kt      # 可切换的解码器选择器（音频软解回退）
        │   └── SleepTimer.kt           # 倒计时退出
        ├── ui/
        │   ├── AppRoot.kt              # 导航（3 个页面）+ 按页换主题
        │   ├── theme/                  # 三套配色（深色外壳 / 浅色外壳 / 播放页）
        │   ├── neu/Neumorphic.kt       # 拟态设计系统
        │   ├── common/
        │   │   ├── Thumbnails.kt       # 异步缩略图
        │   │   └── SecurityDialogs.kt  # 加密 / 解锁 / 解除加密弹窗与进度
        │   ├── home/HomeScreen.kt      # 分组列表 + 继续观看 + 迷你播放条
        │   ├── player/
        │   │   ├── PlayerScreen.kt     # 画面 / 横竖屏控件 / 生命周期 / 防熄屏
        │   │   ├── SegmentLoopPanel.kt # 片段循环面板（A/B 点、循环开关）
        │   │   ├── AudioTrackPanel.kt  # 音轨选择面板
        │   │   └── SleepTimerPanel.kt  # 倒计时面板（预设 + 自定义）
        │   └── settings/SettingsScreen.kt
        └── util/
            ├── NaturalOrder.kt         # 文件名自然序
            ├── ContextExt.kt           # Context → Activity
            └── Formatters.kt           # 时长 / 体积 / 日期格式化
```

---

## 三、构建

### 环境要求

- JDK 17+（AGP 9.4.1 要求）
- Android SDK：`platforms;android-37.0`（**注意**：Android 17 起平台包名带 minor 版本，
  写成 `android-37` 会找不到包）、`build-tools;36.0.0`
  （**不是 37.0.0** —— AGP 9.4.1 在 `compileSdk = 37` 下默认取 build-tools **36.0.0**；
  实测本机只装了 36.0.0 即可构建。老版本这里写的是 `build-tools;37.0.0`，是错的）
- media3 1.11 要求 `minCompileSdk >= 36`，所以 `compileSdk` 不能低于 36

### 命令行

```bash
cd video   # 仓库根目录

export JAVA_HOME="/path/to/jdk-17"          # JDK 17+（AGP 9.4.1 要求）
export ANDROID_HOME="/path/to/android-sdk"
export PATH="$JAVA_HOME/bin:$PATH"

./gradlew :app:assembleRelease   # 2.2 MB，装机用
./gradlew :app:assembleDebug     # 22 MB，含完整符号，便于看崩溃堆栈
```

> 上面两个路径换成你自己的 JDK / SDK 安装位置，或在 `local.properties` 里写
> `sdk.dir=/path/to/Android/sdk`。`local.properties` 不入库。

产物：

| 包 | 路径 | 体积 |
|---|---|---|
| release（推荐） | `app/build/outputs/apk/release/QingYing-1.20.0-release.apk` | **约 6.9 MB**（含 FFmpeg） |
| debug（便于看崩溃堆栈） | `app/build/outputs/apk/debug/QingYing-1.20.0-debug.apk` | 约 30 MB |

装到手机：

```bash
adb install -r app/build/outputs/apk/release/QingYing-1.20.0-release.apk
```

### 签名

release 包用 `keystore/qingying-release.jks` 签名：

- alias：`qingying`
- store / key 密码：`qingying2026`

**这是自签名测试证书，个人自用够用；要上架应用商店请换成你自己的 keystore 并妥善保管**
（丢了就没法覆盖升级）。

> 签名材料**不入库**：`.gitignore` 已忽略 `keystore/`、`keystore.properties`、
> `local.properties`、`build/`、`app/build/`、`*.apk`。

### GitHub Actions 自动编译

仓库自带 `.github/workflows/build-apk.yml`：**打 tag 才触发**（也可在 Actions 页手动触发）。

```bash
git tag v1.20.0          # 需以 v 开头，建议与 versionName 一致
git push origin v1.20.0  # 推上去即触发编译
```

产物有两个去处：

- **GitHub Release**（仅 tag 构建）：自动创建/更新对应 tag 的 Release，并把 APK
  作为附件挂上去，文件名形如 `QingYing-v1.19.0.apk`
  （**附件名必须纯 ASCII**：GitHub 会删掉 Release 资源名里的非 ASCII 字符）
- **Artifact**（tag 与手动触发都有）：名为 `qingying-release-apk`，保留 90 天

#### 签名：必须配 `KEYSTORE_BASE64`，否则 CI 直接失败

**这是唯一一条硬性前置条件。** 仓库 `Settings → Secrets and variables → Actions`
必须配一个 Secret：

```bash
# 名称：KEYSTORE_BASE64
# 值：下面这条命令的输出（一整行 base64）
base64 -i keystore/qingying-release.jks
```

口令的默认值与本地 `keystore.properties` 一致，所以**只需要配这一个 Secret**。
想更严的话把 `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` 也配成 Secret。

没配会怎样：**`Prepare signing key` 这一步直接 `exit 1`，CI 变红。**

为什么不「零配置兜底」用临时 debug keystore 签名？因为那种失败是**静默**的：

| 场景 | 结果 |
|---|---|
| 本地构建包 → 覆盖装本地构建包 | ✅ 同一把钥匙 |
| **GitHub 包 → 覆盖装本地构建包** | ❌ `INSTALL_FAILED_UPDATE_INCOMPATIBLE` |
| **GitHub 包 → 覆盖装上一次 GitHub 包** | ❌ 同样失败（每次 CI 都新生成一把 debug key） |
| F-Droid 包 → 覆盖装以上任一个 | ❌ 又是另一把钥匙 |

用 debug 兜底时，CI 是绿的、Release 有附件、包也能装到**空设备**上 ——
只有「升级」这个场景才暴露。宁可让 CI 红。

工作流里还加了一步 `Verify APK signature`，把 `Signer #1` 的证书指纹打进日志。
本地用同一条命令对照：

```bash
apksigner verify --print-certs app/build/outputs/apk/release/QingYing-1.20.0-release.apk
```

两边的 SHA-256 必须一致（本项目本地是 `3fa551ff…17ec`），否则那个包无法覆盖安装。

> ⚠️ **`.jks` 必须离线备份。** 丢了就永远无法再发能覆盖升级的新版本 ——
> 只能改包名重来。这是唯一一个「丢了就不可逆」的文件。

**已修好并实测确认。** 修复前 CI 出的包是 `CN=Android Debug`（每次还不一样），
配好 Secret 后重新发布的包已变成 `CN=QingYing`，SHA-256 `3fa551ff…17ec`，
与本地构建**完全一致**。下载回来验过：v2 签名通过、包名版本号正确、
不带 `application-debuggable`，是正经 release 包。

> 只装过 `CN=Android Debug` 那个版本的话，换包前需要先卸载一次。
> 此后的 GitHub 包与本地包同签名，可以直接覆盖升级。

---

## 四、几个关键设计

### 1. 播放器为什么必须放在 Service 里

「后台播放音频」这件事，放在 Activity 里做不到 —— 用户一切后台，Activity 随时可能被
系统回收，解码线程跟着没了。所以 ExoPlayer 建在 `MediaSessionService` 里，
UI 通过 `MediaController` 遥控（`SessionToken` + 同进程绑定）。

`MediaController.setVideoSurfaceView()` 会把 Surface 一路转发到 Service 里的播放器
（media3 1.11 的 `MediaSessionStub.setVideoSurfaceWithSize` / `onSurfaceSizeChanged`
就是干这个的），所以画面归 UI 管、解码归 Service 管，两边不打架。

### 2. 后台时为什么要关掉视频轨道

只摘 Surface 不够。ExoPlayer 在 Surface 为空时仍会走视频解码链路，
屏幕关了、人在听声音，这些解码帧全白解。

所以切后台时额外做一件事：
`player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()`
（注意 `setTrackTypeDisabled` 在 **Builder** 上，`TrackSelectionParameters` 自身只有
`disabledTrackTypes` 字段 —— 写成 `TrackSelectionParameters.setTrackTypeDisabled(...)` 是编不过的）。
之后 ExoPlayer 只保留音频轨，功耗立刻降下来，播放位置不受影响。
回前台再打开 —— 视频轨道会重新被选中，画面接着播。

> 副作用：极少数设备上切换轨道会有一瞬间的画面重建（黑一帧），属正常现象。

### 3. 「本片结束后」怎么区分自然播完和手动选集

`Player.Listener.onMediaItemTransition(mediaItem, reason)` 的 `reason` 会告诉你原因：

- `MEDIA_ITEM_TRANSITION_REASON_AUTO` = 上一个播完了自动切下一个 → 该触发倒计时
- `MEDIA_ITEM_TRANSITION_REASON_SEEK` = 用户手动点了别的 → 不该触发

只看「有没有切歌」是不够的，手动选集也会切。所以 `SleepTimer` 只认 AUTO。

### 4. 退出信号用 Channel 而不是布尔状态

倒计时到点 → 暂停播放 → 通知 Activity `finishAndRemoveTask()`。

如果用一个 `exitRequested: Boolean` 状态来传，Activity 重建后会**再次**读到 true，
于是「重开 App 又立刻退出」。改成 `Channel(CONFLATED)` 后事件只被消费一次，不会重复触发。

### 5. 进度为什么按视频单独存，而不是一个「上次看到哪」

一个分组里几十集，进度混在一起就没用了。`PlayProgress` 以视频 id（document uri）为键，
和 `folders` 分开存 —— 播放进度是高频写入（每 5 秒一次），跟视频清单挤在同一个 key 里，
每次回写都要把整个清单重新序列化一遍。

### 6. 数据只回流一次

`LibraryRepository` 启动时从 DataStore `first()` 装载一次，之后本进程就是唯一写入方。

不用 `collect` 持续回流：DataStore 的写是异步的，乐观更新之后回流可能先送来旧值，
把刚写进去的清单盖回去 —— 扫描、补时长这类「连续多次写」的场景下尤其明显。

### 7. 拟态 UI 的物理约束

元素与背景同色，只靠「左上受光 + 右下背光」两个方向的阴影塑造体积。
所以每套主题必须**同时**给出 highlight / shadow 两色 —— 只给一个 elevation 做不出来。

- 外阴影画在背景色**之下**，内阴影画在背景色**之上**，顺序写反就看不见
- 拟态元素自带 `padding(elevation)` 预留阴影空间，占位比视觉面积大一圈是这套风格的固有代价
- 硬件加速下 `setShadowLayer` 对非文本绘制从 **API 28** 起才生效，
  更低版本会退化成扁平卡片（功能不受影响）

### 8. 音频解不了时为什么先换解码器，而不是直接软解

`DefaultRenderersFactory.setEnableDecoderFallback(true)` 让首选解码器失败后自动试下一个候选；
再叠一个可切换的 `MediaCodecSelector`：第一次音频解码失败时把**音频轨**切成软解优先重试，
仍失败才关音轨静音。

只切音频不切视频：软解 4K 视频会明显掉帧，而这类失败几乎都出在音频上。

换解码器**不需要 FFmpeg 扩展** —— 系统自带的 C2 软解（`c2.android.*`）已经覆盖
mp3 / aac / flac / opus / vorbis 等常见编码。只有 MP2、AC3、DTS 这类「系统里压根没有
解码器」的，才需要真正的软解库。

---

## 五、已知限制

- **不支持画中画（PiP）**。需求里没提，加进来会让 Activity 的生命周期与
  Surface 归属复杂一大截，不值得。
- **不做在线播放**。输入只有 SAF 授权目录；联网仅限「检查更新」这一个手动动作，
  不上传任何数据。
- **应用内更新在 F-Droid 版上不可用**：F-Droid 用自己的密钥签名，与 GitHub / 本地包
  不同，装上必然失败。代码按安装来源识别 F-Droid 并提前拦住。
- **零运行时权限**：目录走 SAF，防熄屏走 Window flag，都不需要权限。
  Android 13+ 不申请通知权限，代价是通知栏里没有播放控件（后台播放本身不受影响）。
  在线更新引入的 `INTERNET` / `REQUEST_INSTALL_PACKAGES` 都是安装期权限，同样不弹框。
- **格式支持取决于设备解码器**。ExoPlayer 自带 mp4 / mkv / webm 的软解与封装支持，
  但 rmvb、部分 HEVC 10bit、带 DRM 的文件能否播取决于厂商解码器。
  播不了会给分类后的错误提示，不是静默黑屏。
  - **AVI 的音轨是常见坑**：里面常封 MPEG-1 Layer II（MP2）或 AC3，MIME 可能报「支持」
    但真解码失败。v1.11.0 起音频统一走自编的 FFmpeg，MP2 / AC3 / DTS 都能正常出声
  - **RMVB 是真的不支持**：这是**容器**问题，不是编码问题 —— ExoPlayer 没有 RealMedia
    提取器，而内置 FFmpeg 只提供解码器、不提供解复用器，所以连轨道都读不出来。
    v1.10.1 起选中 .rm/.rmvb 会直接给结论，不再走一遍注定失败的 prepare。
    只能转码（`ffmpeg -i in.rmvb -c:v libx264 -c:a aac out.mp4`）
  - **内置软解的音轨白名单**：AC3 / EAC3 / DTS / TrueHD / **MP2** / AAC / MP3 / FLAC /
    Opus / Vorbis / ALAC。WMA、RealAudio（cook）、ATRAC、APE 不在其中，需要转码
  - **音频一律软解**：扩展渲染器排在平台渲染器前面（`EXTENSION_RENDERER_MODE_PREFER`），
    因为 MP2 的 MIME 也是 `audio/mpeg`，系统的 MP3 解码器会「声称支持」，兜底模式轮不到它。
    视频不受影响，仍是硬件解码
- **时长 / 分辨率探测是逐个文件做的**，超大目录首次展开会看到「正在读取时长…」停留一会儿。
- **缩略图不落盘**，只做内存缓存（16 MB LRU）；每次冷启动都要重新取帧。
- **扫描上限 3000 个文件 / 8 层深度**，超出部分不收录（`VideoScanner` 里的常量）。
- 应用**不跟随系统深色模式**，外壳配色由 App 内设置控制。
- **片段循环不是逐帧精确的**：靠 50ms 轮询位置再 `seekTo`，每圈可能过冲几十毫秒；
  片段本身也不落盘，切到别的视频就清除（同一次观看里退出播放页再回来仍然保留）。
- **循环期间「播完当前视频后」的倒计时不会触发** —— 视频永远播不完，这是语义上的必然。
- **手动横屏依赖 `requestedOrientation`**：平板、折叠屏、分屏模式下 Android 12+
  可能忽略这个请求（系统优先大屏/多窗口布局），此时按键不会生效。
- **加密 / 解除加密需要写权限并保持应用在前台**：视频文件可能很大，逐文件流式加解密；
  中途退出不会丢失已失败的文件，但需要重新操作。加密后的视频缩略图用占位图标，
  因为密文无法交给系统媒体库取帧；时长 / 分辨率在加密前已趁明文补齐。
- **自动连播遇到锁定文件会停下报错**：解锁文件 A 后自动连播到锁定文件 B 时，
  会显示「加密视频无法播放」的错误卡片（需要回到列表输入列表锁定密码解锁 B），
  锁定文件不会静默跳过。
- **删除加密文件是永久删除**：密文一旦删除无法恢复（不需要也不存在「找回密钥再解密」），
  删除前的确认弹窗里已写明。

---

## 六、验证状态

**已验证：**

- `assembleDebug` / `assembleRelease` 均构建通过，Kotlin 编译**零警告**，
  `lintVitalRelease` 通过
- release APK 经 `apksigner` 校验签名通过（CN=QingYing）
- 依赖链路核实：`MediaController.setVideoSurfaceView` 与
  `MediaSessionStub.setVideoSurfaceWithSize` 在 media3 1.11.1 中确实存在（javap 核过），
  即「UI 挂 Surface → Service 里的播放器渲染」这条链路成立
- 进度条拖动链路：`NeuSlider` 已接上 `onValueChangeFinished`，
  「拖动中」的临时值会在抬手时提交给 `seekTo`（此前这个回调漏接，导致拖了没反应）
- CI 签名两条路径都验证过：本地模拟（抽出 `Prepare signing key` 脚本执行）
  未配 `KEYSTORE_BASE64` → 退出码 1、不写任何 env；
  **以及真实 CI 产物**：配好 Secret 后重打 tag，从 GitHub Release 下载附件验签，
  签名 `CN=QingYing`、指纹 `3fa551ff…17ec`，与本地构建一致
- **v1.3.0（片段循环）**：`./gradlew :app:assembleRelease` 通过，
  含 `lintVitalRelease` 与 R8 压缩；产物 `QingYing-1.3.0-release.apk` 2.2 MB。
  该次构建在**没有签名密钥**的机器上完成，`apksigner verify` 报
  `Missing META-INF/MANIFEST.MF`（未签名），与 F-Droid 路径的预期一致
- **v1.3.0 的 CI 产物**：推 `v1.3.0` 后 `Build Release APK` 跑通，Release 附件
  `QingYing-v1.3.0.apk`（2.2 MB）验签为 `CN=QingYing`、SHA-256 `3fa551ff…17ec` ——
  与本地构建同一把钥匙，可以直接覆盖升级
- **v1.4.0（手动横屏）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  CI Run 7 成功；Release 附件 `QingYing-v1.4.0.apk`（2.2 MB）验签同样是
  `CN=QingYing` / `3fa551ff…17ec`
- **v1.5.0（音轨降级）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  CI Run 8 成功；Release 附件 `QingYing-v1.5.0.apk`（2.2 MB）验签为
  `CN=QingYing` / `3fa551ff…17ec`。降级判定依赖 media3 报错文本里的渲染器类名
  （`MediaCodecAudioRenderer`），属于实现细节耦合 —— 见下方「未验证」，
  没有真实 MP2 样本时不能算验证完成
- **v1.6.0（全屏手势）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  Kotlin 编译零警告；CI Run 9 成功，Release 附件 `QingYing-v1.6.0.apk`（2.2 MB）
  验签 `CN=QingYing` / `3fa551ff…17ec`。手势的实际手感与冲突处理尚未真机复核
- **v1.7.0（左右滑快进快退）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  Kotlin 编译零警告；CI Run 10 成功，Release 附件 `QingYing-v1.7.0.apk`（2.2 MB）
  验签 `CN=QingYing` / `3fa551ff…17ec`。轴向分流的手感尚未真机复核
- **v1.7.1（实时预览 + 幅度可配）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  Kotlin 编译零警告；CI Run 11 成功，Release 附件 `QingYing-v1.7.1.apk`（2.2 MB）
  验签 `CN=QingYing` / `3fa551ff…17ec`。节流实时 seek 的流畅度尚未真机复核
- **v1.8.0（应用内更新）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  Kotlin 编译零警告；CI Run 12 成功，Release 附件 `QingYing-v1.8.0.apk`（2.2 MB）
  验签 `CN=QingYing` / `3fa551ff…17ec`。检查 / 下载 / 安装整条链路尚未在真机跑通
- **v1.8.1（音频软解回退）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  Kotlin 编译零警告；CI Run 13 成功，Release 附件 `QingYing-v1.8.1.apk`（2.2 MB）
  验签 `CN=QingYing` / `3fa551ff…17ec`。软解回退与静音降级都还没在真机样本上验证
- **v1.8.2（更新按钮卡死修复）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  Kotlin 编译零警告；CI Run 14 成功，Release 附件 `QingYing-v1.8.2.apk`（2.2 MB）
  验签 `CN=QingYing` / `3fa551ff…17ec`。修复点是「检查成功进入 UpToDate 后没有出口」，
  已按状态逐个补齐
- **v1.8.3（下载进度条）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  Kotlin 编译零警告；CI Run 15 成功，Release 附件 `QingYing-v1.8.3.apk`（2.2 MB）
  验签 `CN=QingYing` / `3fa551ff…17ec`。进度依赖 `DownloadManager` 的字节数，
  尚未在真机观察过跳变
- **v1.9.0（多音轨 / 去浮层 / 锁定）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  Kotlin 编译零警告；CI Run 16 成功，Release 附件 `QingYing-v1.9.0.apk`（2.2 MB）
  验签 `CN=QingYing` / `3fa551ff…17ec`。音轨切换与锁定交互尚未真机验证
- **v1.9.1（静默无音轨兜底）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  Kotlin 编译零警告；CI Run 17 成功，Release 附件 `QingYing-v1.9.1.apk`（2.2 MB）
  验签 `CN=QingYing` / `3fa551ff…17ec`，并确认 dex 里包含新提示文案。
  需要一条「编码不被支持」的样本来验证提示是否弹出
- **v1.10.0（FFmpeg 软解）**：本地 `assembleRelease` 通过（含 `lintVitalRelease` / R8），
  Kotlin 编译零警告；CI Run 18 成功，Release 附件 `QingYing-v1.10.0.apk`（9.1 MB，
  含 arm64-v8a / armeabi-v7a 两套 FFmpeg 库），验签 `CN=QingYing` / `3fa551ff…17ec`。
  **AC3 是否真的出声还没在真机验证** —— 这是这一版最需要确认的事
- **v1.10.1（RealMedia 预检与白名单说明）**：本地 `assembleRelease` 通过（含
  `lintVitalRelease` / R8），Kotlin 编译零警告；CI Run 19 成功，Release 附件
  `QingYing-v1.10.1.apk`（9.1 MB）验签 `CN=QingYing` / `3fa551ff…17ec`。
  只改提示与预检，不改解码路径
- **v1.11.0（自编 FFmpeg，补上 MP2）**：本地 `assembleRelease` 通过（含
  `lintVitalRelease` / R8），Kotlin 编译零警告；CI Run 20 成功，Release 附件
  `QingYing-v1.11.0.apk`（7.25 MB）验签 `CN=QingYing` / `3fa551ff…17ec`。
  已确认包内 `libffmpegJNI.so` 含 `ff_mp2_decoder` 符号。
  **MP2 实际出声尚未真机验证**
- **v1.12.0（新图标）**：本地 `assembleRelease` 通过，Kotlin 编译零警告；CI Run 21 成功，
  Release 附件 `QingYing-v1.12.0.apk`（7.25 MB）验签 `CN=QingYing` / `3fa551ff…17ec`。
  图标是纯矢量（无位图资源），已在 512px / 48px 两档渲染确认可辨识；
  各家启动器的遮罩形状（圆形 / 方圆形）没有逐一验证
- **v1.20.0（图标式安全状态直接操作 + 列表默认锁定 + 去掉锁定密码）**：`:app:compileDebugKotlin -x :app:packageDebugResources`
  编译通过（零警告）。列表 / 文件状态改为无文字图标按钮（图标形状 + 高亮色区分，点击直接锁定/解锁/加解密）；
  文件移除「锁定」操作，只保留加密/解密，锁定仅针对列表；设置密码后列表立即锁定，且每次启动自动恢复锁定态；
  分组菜单新增「去掉锁定密码…」（确认后取消锁定并删除列表密码，已加密文件仍可用原密码解开）。
  真机上需复核：点图标直接操作、设置密码后进列表需输密码、重启后默认锁定、去掉密码流程
- **v1.19.0（全新加密设计 QYENC003，不再兼容旧密文格式）**：`:app:compileDebugKotlin -x :app:packageDebugResources`
  编译通过（零警告）。移除 `QYVENC01` / `QYENC002` / sidecar / 列表级加密迁移 / 条目内的 lock 字段；
  `PlaylistCrypto` 重写为单一 `QYENC003` 容器：头部 salt / iterations / fileId 作 AAD 认证，
  文件密钥用 HMAC 按标签派生 metaKey / bodyKey 分离用途，元数据（含原名 / 路径 / CTR IV）随密文自描述；
  解锁 / 解密只从密文头部取密钥信息，数据库与设备密钥库都不再参与恢复；扫描改为以磁盘密文为准；
  启动时按 `AppPrefs.cryptoRevision` 一次性重置旧列表密码 / 锁定态并移除读不了的旧加密条目。
  JVM 独立测试覆盖：往返、错密码拒绝、头部逐字段篡改检测、旧魔数拒绝、非对齐随机定位切片、
  密码校验值；真机仍需复核加密 / 解锁 / 解除加密 / 重装后从 `.venc` 恢复
- **v1.18.0（列表锁定与文件加密分离 + 自描述密文 QYENC002 + 解密提速）**：`:app:compileDebugKotlin -x :app:packageDebugResources`
  编译通过（零警告）。「锁定列表」只锁定列表本身（不再顺带加密文件），新增独立的「加密列表全部文件」；
  列表头 / 文件行增加「已锁定 / 未锁定」「未加密 / 已加密 / 已锁定」标签；解密改为 64KB 手动缓冲 + 批量落盘一次；
  新密文 `QYENC002` 头部自带 salt / iterations / wrappedKey，GCM 元数据包原名与格式信息，
  扫描可直接发现并恢复，解锁时自动自愈 `folderLock` / `kekEnvelope`；旧 `QYVENC01` 兼容解密。
  真机上需复核：重装后添加目录 → 解锁密文恢复原名并可播放；锁定 / 解锁列表；解除加密速度
- **v1.17.0（修复设置密码闪退 + 锁定列表 / 菜单文案优化）**：`:app:compileDebugKotlin -x :app:packageDebugResources`
  编译通过。闪退根因：`DeviceKeyStore.wrap` 用 AndroidKeyStore 密钥加密时由调用方传入了
  `GCMParameterSpec`，而 AndroidKeyStore 默认要求随机 IV，会抛 `InvalidAlgorithmParameterException`；
  已改为让 Cipher 自行生成 IV 并保存 `cipher.iv`，`wrap` 失败返回 null 不崩溃，弹窗提交也统一
  try/catch 兜底。菜单「设置列表密码…」简化为「设置密码」；新增「锁定列表」：设过密码后即可用，
  不管文件是否已加密（未加密先加密、已加密重新锁定）。真机上需复核设置密码不闪退、锁定列表生效。
- **v1.16.0（修复重扫误删加密条目 + sidecar 防丢恢复）**：`:app:compileDebugKotlin -x :app:packageDebugResources`
  编译通过。重扫不再依赖 `exists()` 删除加密条目（全部保留）；隐藏 `.venc.meta` sidecar 在
  加密时写入、解除加密 / 删除时清理、扫描时用于恢复丢失条目并给老条目补写；
  删除单个加密文件改为按「还能否读到文件」判断是否已不存在，不再被 `exists()` 误判。
  真机上需要再验证：加密 → 重扫 → 条目仍在；删除 / 解除加密后 sidecar 也被清理；
  清应用数据后重新添加目录能从 sidecar 恢复并输入密码解锁
- **v1.15.0（加密体验重构 + 列表密码免密加密）**：`:app:compileDebugKotlin -x :app:packageDebugResources` 编译通过；
  沙箱内 AAPT2 `packageDebugResources` 报 `Operation not permitted`，未出完整 APK。
  AES-CTR 随机定位解密算法与 KEK 包裹 / 解包链路（同 salt 批量派生、独立 salt/密码、
  错误密码拒绝、按 salt 缓存批量解密）已用 JVM 模拟测试覆盖不同文件长度 / 偏移 /
  读取块大小（含非 16 字节对齐位置与末尾部分块）。设备密钥库包裹 KEK 再用密码派生 KEK
  解文件密钥的链路与解密路径完全一致。真机上的 AndroidKeyStore 主密钥生成、SAF 写权限、
  创建隐藏 `.venc` 文件、ExoPlayer 实际播放与拖动尚未验证

**未验证：**

- **整机运行** —— 尚未在真机或模拟器上做过功能与视觉复核
- 各种封装格式的实际解码表现（尤其是 mkv 内封字幕、HEVC、RMVB）
- 后台播放在不同厂商 ROM 上的保活表现（国产 ROM 对前台服务有额外限制）
- 横屏沉浸式在挖孔屏 / 手势导航设备上的实际表现
- **片段循环的听感**：每圈回跳时是否有一帧黑场、长片段连续循环几十圈后是否累积漂移
- 片段循环的 50ms 轮询在低端机上的额外功耗（相对正常 200ms 轮询）
- **手动横屏在平板 / 折叠屏 / 分屏模式下的表现**（这些场景系统可能忽略方向请求）
- **音轨降级在真实文件上的表现**：本地没有 MP2/AC3 音轨的 AVI 样本，
  判定逻辑（渲染器类名匹配）与「降级后能否继续播」都还没在真机复核
- 错误分类对 `ERROR_CODE_*` 的映射是否覆盖了实际遇到的所有失败
- **全屏手势的手感**：左右半屏判定是否准确、与进度条/面板的触摸冲突、
  亮度在开了「自适应亮度」的机型上是否会被系统拉回
- **左右滑与上下滑的轴向分流**：斜向拖动时谁先越过 slop 决定走哪条路，
  真机上是否会出现「想调音量却跳了进度」
- **节流实时 seek 的实际流畅度**：180ms 一次在低端机上是否仍会顿、拖动时音频是否断续
- **应用内更新的完整链路**：GitHub API 解析、`DownloadManager` 下载、`FileProvider`
  调起安装器、「安装未知应用」授权回来后的重试，全都还没在真机跑过
- **音频软解回退是否真的生效**：需要一条「硬解失败、系统软解能解」的样本；
  另外 `MediaCodecSelector` 只在 prepare 时重新查询，重试链路是否真换掉解码器要真机确认
- **多音轨切换**：需要一条真的有多条音轨的 MKV / AVI；override 是否立即生效、
  下一条视频是否回到自动选轨，都要真机确认
- **文件加密完整链路**：真机上首次加密任一文件时设置列表锁定密码 → 文件管理器确认原文件
  消失且只剩隐藏 `.venc` → 用同一密码单独加密另一个文件（无需再设置）→ 点击锁定文件输
  列表密码解锁播放 → 拖动进度 → 锁定 / 解除加密 → 删除加密文件（不输密码直接删）→
  重启后全部回到锁定状态；以及忘记密码无法恢复的预期提示

建议装机后重点确认这几处：

- **检查更新**：设置 → 关于 → 检查更新 → 当前已是最新时应显示「已是最新版本」；
  **按钮不能消失**，应能连续点第二次；把 `versionName` 临时改低再打一个包，
  可验证「发现新版本」这条分支
- **下载安装**：点「下载并安装」→ 设置页应出现进度条与百分比（同时通知栏也有进度）→
  完成后弹出系统安装器 → 覆盖安装成功；首次应被引导去打开「安装未知应用」，
  回来点「继续安装」应能接着装

- **全屏手势**：左半屏上下滑 → 音量变化并显示百分比；右半屏上下滑 → 亮度变化；
  退出播放页后亮度应回到系统设置；拖动进度条时不应误触发音量/亮度
- **左右滑**：横向拖动 → 画面**跟着手指跳**，但**不应出现**中央的 `+0:15` 浮层；
  设置里把幅度改成 30 秒 / 5 分钟后，同样一段拖动应给出明显不同的跨度；
  竖着滑仍然是音量/亮度；拖动进度条时不应触发
- **音轨**：放一个多音轨文件 → 顶栏出现「音轨」→ 选中另一条应立即换声；
  自动连播到下一集后应回到默认音轨
- **没声音的文件**：应弹出「音轨（XXX）本机解不了」的提示。提示里的编码如果是
  AC3 / DTS / MP2，说明系统里根本没有该解码器 —— 换音轨或转码，不是播放器的 bug
- **AC3 音轨（v1.10.0）**：放之前那个剧场版 → 应能正常出声、提示不再出现；
  若仍提示「AC3 解不了」，说明 FFmpeg 渲染器没被选中，需要抓日志看 `NextRenderersFactory`
- **锁定**：横屏点锁 → 控件消失、滑动不再改音量/亮度/进度；
  点左下角「已锁定」应解锁并恢复控件；转回竖屏应自动解锁
- **音轨降级**：找一个音轨是 MP2 的 AVI → 应先切软解重试；软解也不行才提示「已静音播放」，
  画面正常；切到下一集后声音应恢复。错误卡片里的「解码器：xxx」要能看出是哪条解码器挂的
- **错误分类**：放一个 RMVB → 应提示「容器不支持」而不是笼统的「编码不支持」
- **手动横屏**：竖屏点全屏键 → 应立刻转横屏、播放位置不断；横屏点退出 → 回竖屏；
  返回列表页不应还卡在横屏
- **片段循环**：播到中间点「设 A」，再播几秒点「设 B」→ 应立刻跳回 A 继续播；
  进度条下方应出现区间条；点「循环关」应停止回跳但保留 A/B；切下一集后 A/B 应清空
- **进度条**：按住拖动、松手 → 应跳到目标位置；单击轨道 → 也应跳过去
- **横竖屏**：播放中旋转 → 画面与播放位置都不能断；横屏应自动隐藏系统栏
- **防熄屏**：播放页停住不动，超过系统熄屏时间 → 屏幕不应灭；
  按 Home 键切后台 → 屏幕应能正常熄灭
- **倒计时**：预设档与自定义（如 3 分钟）都要能起算；
  到点应停声并退出到桌面，「仅暂停」档应只停声不退
- **后台播放**：播放中按 Home 键 → 声音应继续；息屏后声音应继续
- **画面比例**：竖屏视频（手机拍的）不应被拉扁
- **拟态阴影观感**：深色外壳下对比度天然偏弱，看是否够用

---

## 七、许可

本项目采用 **[Apache License 2.0](LICENSE)** 授权。

可自由使用、修改、分发（包括商用），需保留版权声明与许可副本。选择 Apache-2.0 而不是
GPL 系，是因为它与本项目依赖（AndroidX / Media3 / kotlinx.serialization）的许可一致，
且不要求衍生作品开源。

### 关于 F-Droid

收录材料在 [`fdroid/`](fdroid/README.md)，完整步骤见
[`fdroid/README.md`](fdroid/README.md)。要点：

1. **构建在无签名密钥时也能通过** —— 已**实测**。
   `app/build.gradle.kts` 在既没有 `KEYSTORE_PATH` 环境变量、也没有仓库内
   `keystore.properties` 时，会产出**未签名**的 release 包而不是构建失败，
   F-Droid 拿去用自己的密钥重新签名。
   实测方式：从 `v1.2.0` 这个 tag 克隆一份干净检出（没有密钥、没有 `local.properties`），
   跑 `:app:assembleRelease` —— 构建通过，产物 `QingYing-1.2.0-release.apk`，
   `apksigner verify` 报 `Missing META-INF/MANIFEST.MF`，即未签名。
2. **提交构建配方**：见
   [`fdroid/metadata/com.azhan.qingying.yml`](fdroid/metadata/com.azhan.qingying.yml)。
   把它复制到 `gitlab.com/fdroid/fdroiddata` 的 `metadata/` 目录
   （文件名必须是 `com.azhan.qingying.yml`），然后提 MR。
   配方里 **必须写 `output`** —— 本项目把产物名改成了 `QingYing-<versionName>-release.apk`，
   不是默认的 `app-release-unsigned.apk`。
3. **每次发版必须递增 `versionCode`**：F-Droid 靠 `versionCode` 判断新旧，
   一直停在 `1` 会导致新版本无法被识别。

注意：F-Droid 版与本地 / CI 版**签名不同**，用户切换时需要先卸载旧版。
另外本项目用 AGP 9.4.1 + `compileSdk = 37`，F-Droid 构建服务器能否装到对应 SDK
需要在 MR 评审时确认 —— **元数据里没有任何字段能指定 JDK 或 SDK 版本**（查过文档，确实没有），
这一点我无法在本地验证。

---

## 八、文档与实现一致性

README 里凡**能被代码证伪**的说法，都要能核对 —— 因为这类错**没人会替你发现**：
编译、lint、单测都不管「文档里写的函数名到底存不存在」。
照着错的写，第一行就编不过，或者更糟：**看着没问题，实际没生效**。

v1.0.0 发布前做了一次核对，下面记录**改了什么、为什么错、以及哪些查不到**。
（这一节是 v1.0.0 那次的历史记录，保留原文不随后续版本改动。）

### 本次修正的 4 处不一致

| 位置 | 原来写的（错） | 实际实现 | 为什么错 |
|---|---|---|---|
| 环境要求 | 旧写法：`build-tools;37.0.0` | AGP 9.4.1 在 `compileSdk = 37` 下默认取 **36.0.0** | 凭「compileSdk 37 ⇒ build-tools 37」想当然。实测本机只装 36.0.0 即可构建，AGP 自己的 lint 模型里也写着 `build-tools/36.0.0`。CI 里跟着装 37.0.0 是多余的 |
| 关键设计 2 | 旧写法：`TrackSelectionParameters.setTrackTypeDisabled(...)` | 该方法在 **`TrackSelectionParameters.Builder`** 上；`TrackSelectionParameters` 自身只有 `disabledTrackTypes` 字段 | **不存在的 API** —— 照抄的人第一行就编不过 |
| 功能清单 2 | 旧写法：`handleAudioBecomingNoisy` | `ExoPlayer.Builder.setHandleAudioBecomingNoisy(true)` | 少了 `set` 前缀，源码里 grep 不到 |
| 功能清单 1 | 旧写法：只列了 17 种扩展名 + 「等」 | `VideoScanner.VIDEO_EXTENSIONS` 是 **21 种** | 一个「等」字掩盖了 4 种漏列（3g2 / asf / rm / mpeg） |

### 核对方式

把 README 里**反引号包住的标识符**与**结构树里的路径**全抄成清单，逐个去源码里 grep：
「找不到」的再人工判断是**真错**、还是**库符号**（第三方类名在项目源码里当然找不到）。

本次清单共 80 余个标识符，命中 4 处真错（上表），其余为库符号、Gradle 任务名、
GitHub Secrets 名或「讨论旧写法」的语境。

### 这次查不到的（写在这里，免得下一个人重复尝试）

- **库符号**：`MediaSessionStub.setVideoSurfaceWithSize`、`onSurfaceSizeChanged`
  在项目源码里 grep 不到，但它们**真实存在**于 media3 1.11.1 —— 这类只能靠 `javap` 核
  （本次核过，结论：存在）。
- **抽象原则与权衡**：无法被证伪，不纳入核对。
- **「讨论旧写法」的标识符**：如 `exitRequested: Boolean` 出现在「为什么**不**用布尔状态」一节。

> **判据：说「某个东西不存在 / 不要用某个写法」时，必须把否定词写出来。**
> 否则核对脚本会（正确地）把它当成正向陈述，报出误报 ——
> 光挂一个 `⚠️` 符号不算数，豁免要基于**行里说了什么**，不是**行上挂了什么**。

### 一句话总结

**文档里的每一个具体名字，都要能被指到代码里的同一处。**
指不到就删掉或标注「尚未落地」—— 宁可少写，不要写错。

---

## 许可证

本项目按 **GPL-3.0-only** 发布，全文见 `LICENSE`。

原因：内置的音频软解是 FFmpeg。它以 **LGPL-2.1+** 编译（`--disable-gpl`），
静态链接进 `libffmpegJNI.so`。LGPL 对静态链接有「允许用户重新链接」的义务，
把整个项目按 GPL-3.0 发布是满足它最省事的方式 —— 源码、构建脚本都在仓库里。

| 组件 | 用途 | 许可证 |
|---|---|---|
| AndroidX / media3 | UI、播放内核 | Apache-2.0 |
| FFmpeg 7.1.1 | 音频软解（AC3 / EAC3 / DTS / TrueHD / MP2 / AAC…） | LGPL-2.1+（`--disable-gpl`） |
| media3 decoder_ffmpeg | JNI 桥与 AudioRenderer | Apache-2.0 |

体积：release APK **约 6.9 MB**（只保留 arm64-v8a 与 armeabi-v7a，`.so` 压缩打包）。
FFmpeg 只编了音频解码器，没有视频解码器，所以比上一版用现成 AAR 时还小。
