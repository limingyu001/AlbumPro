# 照片上墙（albumPro）— 手机头显基础壳子原型

一个原生 Android 手机头显（Cardboard 式盒子）原型：普通模式下从手机相册多选照片上墙；戴上头显后横屏全屏、左右眼双画面、陀螺仪跟随头部转动，在软木墙房间四周环视自己添加的照片；注视照片约 1.5 秒放大查看，注视返回牌回到墙面，注视退出牌或按系统返回键退出头显。

进入头显后带**完整姿态自动校准**（不再只调水平朝向），并支持头显内随时用**长按音量键**或**注视「视角回正」牌**重新校准俯仰/横滚/水平朝向。

不接入 AI，不做剪辑。照片只保存在本机应用私有目录。

---

## 1. 交付物

| 项目 | 值 |
| --- | --- |
| APK 文件 | `dist/albumPro-debug.apk` |
| 大小 | 7,953,036 字节（约 7.95 MB / 7.58 MiB） |
| SHA-256 | `F4693195A8F58F463C74038958473F1D8E9EA451BB7F1482E48ACEE215501555` |
| 包名 | `com.storyforge.albumpro` |
| 版本 | versionName 1.0 / versionCode 1 |
| 签名 | Android Debug（APK Signature Scheme v2 校验通过） |
| 最低系统 | Android 9（API 28） |
| 目标系统 | Android 14（API 34） |
| 架构 | 无原生 .so，纯 Kotlin/Java + AndroidX，全 ABI 通用 |

> 验证状态说明：
> - **上一版（闪退修复 + 防重复放大 + 音量长按 500ms）已在连接的 RedMagic 真机（型号 23117RK66C，Android 16 / API 36）上通过 adb 实测**：普通页/校准对话框/删除确认框正常；进入头显正常渲染（`surface=2400x1080`、`eyeFBO=1200x1080`、日志 `fps≈60`）；返回键关闭放大后不再自动重开、再按退出；音量键按住 900ms 触发回正并关闭放大；无崩溃日志。
> - **本版新增的完整姿态自动校准/手动校准代码已完成编译、70 项 JVM 单测、Lint 与着色器校验，但手机在安装前已断开连接，尚未在本版上做真机运行验证**；自动校准的触发体感与校准效果需按第 8 节实测确认（详见第 9 节）。

---

## 2. 技术选型

**Kotlin + 原生 Android（AppCompat / Activity / RecyclerView）+ 自写 OpenGL ES 3.0 立体渲染管线**，不使用 Unity、WebView + Three.js 或 Cardboard SDK。

选型理由：
- **最快出可安装 APK**：本机已有 Android SDK 34、Gradle 8.7、AGP 8.5.2、Kotlin 1.9.24 缓存，不引入大型引擎和额外构建链；APK 约 7.95 MB。
- **陀螺仪延迟低**：`TYPE_GAME_ROTATION_VECTOR` 以 `SENSOR_DELAY_FASTEST` 在独立 `HandlerThread` 采样，GL 线程每帧只读取最新四元数，不做额外平滑/插值；姿态到绘制之间没有 WebView 桥接。
- **双眼渲染可控**：自己实现离屏双眼纹理 + 桶形畸变/色差预校正通道，IPD、水平/垂直偏移、FOV、畸变强度全部可校准。
- **照片层与界面层独立**：环境层一次性烘焙为 cubemap 并缓存到磁盘，照片增删只重算照片层排布和纹理。

---

## 3. 架构与关键实现

### 3.1 普通模式
- `MainActivity` + `PhotoAdapter` + `PhotoRepository`：系统文件选择器 `ACTION_OPEN_DOCUMENT` 多选图片 → 复制原图到 `filesDir/photos/<id>.orig` → `ImageDecoder` 按 EXIF 方向解码并生成 360px 缩略图 → 写 `index.json`。
- 页面提供添加照片、缩略图网格、逐张删除（确认对话框）、校准入口、进入头显按钮；最多 48 张，超出时阻止添加并提示。
- 删除只删应用私有副本，不影响相册原图。

### 3.2 头显模式
- `HeadsetActivity`：`sensorLandscape` 横屏、沉浸式全屏（`setContentView` 安装 DecorView 后再设置沉浸式，修复了 Android 16 上 `window.insetsController` 空指针闪退）、`FLAG_KEEP_SCREEN_ON` 常亮；`GLSurfaceView` 3.0 上下文、`RENDERMODE_CONTINUOUSLY` 由垂直同步驱动。支持手机顶部朝左/朝右放入（`ROTATION_90↔270`）；`DisplayListener` + 姿态跟踪每 150ms 轮询真实 `Display.rotation` 双重保障，避免横竖屏切换时沿用旧映射。
- **环境层 `EnvironmentLayer` / `CorkEnvironment`**：程序化生成软木墙房间（暖棕软木、胡桃木踢脚线、浅木顶角线、拼块木地板、米白暖光天花板），烘焙为 6 面 1024×1024 cubemap，按 OpenGL cubemap 方向约定映射；首次生成后缓存到 `filesDir/env/cork_room_v1_1024.rgba`（约 25 MB），主页面启动时后台预热。之后每帧每眼只需一次全屏 cubemap 采样；**照片增删不会重建环境层**。
- **照片层 `PhotoLayer` + `WallLayout` + `PhotoTextureCache`**：
  - 照片按添加顺序均衡分到四面墙；每面墙在安全区（宽 4.30m、高 1.50m）内枚举网格，选择卡片总面积最大且更紧凑的方案；卡片等比居中于单元格，严格不重叠、不出墙。
  - 墙面纹理长边 512px（mipmap + 各向异性过滤）；放大时单独为当前照片加载长边 2048px 纹理，退出放大立即释放；背景线程解码，GL 线程每帧最多上传 4 张，上传后立即 `recycle` Bitmap；墙面纹理 LRU 预算 64 MiB。
- **透镜畸变与立体渲染 `HeadsetRenderer` / `StereoWarpMath` / `GlPrograms`**：
  - 每只眼先渲染到一张离屏颜色+深度 FBO（源视场比屏幕视场更宽，覆盖畸变 overscan），再通过独立**畸变通道**把该眼纹理贴回屏幕左/右半屏。
  - 畸变公式：输出 NDC `s` 先减去校准偏移，`q = s - shift`，`p = (q.x*A, q.y)`，`r = |p| / sqrt(A²+1)`，`base = 1 + k1 r² + k2 r⁴`；采样源纹理 `UV = 0.5 + p * factor * tanHalfScreenY / (2A·srcTan, 2·srcTan)`，红/蓝通道分别用 `base ± chroma·r²` 做色差预校正。默认 100% 强度对应 `k1=0.25, k2=0.10, chroma=0.0015`，校准范围 0–150%。
  - overscan 按（含偏移的）输出视口四角动态计算并加 0.2% 保险系数，避免屏幕边缘采样越界出现拖影。该数学与片元着色器一一对应，并有 JVM 单测覆盖。
  - 左/右眼相机沿 +X 偏移 ±IPD/2；同一 FBO 复用于两眼；FBO 最大边限制 1280px（高分屏适当降采样，换取 60fps）。
  - 每约 2 秒在 logcat 输出实际 `fps`、FBO/屏幕尺寸、放大状态，方便验收。
- **校准 `CalibrationStore`（双眼/镜片参数）**：普通页面「校准」对话框保存并持久化：瞳距 50–75 mm（默认 63）、水平偏移 −12%…+12%（双眼外扩，默认 0）、垂直偏移 −12%…+12%（默认 0）、单眼垂直视场角 60–100°（默认 75）、桶形畸变预校正强度 0–150%（默认 100）。偏移作用于畸变通道的光学中心：左眼 `(-h, +v)`、右眼 `(+h, +v)`。这些参数在下次进入头显时生效。
- **头部姿态与完整姿态校准 `HeadTracker` / `OrientationMath`**：
  - 传感器：优先 `TYPE_GAME_ROTATION_VECTOR`，降级 `TYPE_ROTATION_VECTOR`，再降级陀螺仪四元数积分。
  - 数学：四元数→3×3 `R`（device→world）；`D`（display→device，按真实 `Display.rotation`）；`W = R·D`（相机/显示→传感器世界）。不再只保存 yaw 偏移，而是保存完整 3×3 偏移 `M`（虚拟房间→传感器世界）：`V = Wᵀ·M`。校准时把当前 `W` 与期望虚拟视角 `V_des` 对齐：`M = W·V_des`，因此可同时修正水平、俯仰与横滚。
  - **自动校准（进入头显时）**：先以旧的“重力+yaw”方式临时显示；画面中心下方出现提示条「自动校准中：请正视前方并保持不动」。当检测到屏幕上方大致朝上（世界 +Y 在相机 up 轴分量 > 0.65，约 49° 内，排除竖拿/平放）且角速度 < 约 4.6°/s 持续 0.9 秒，就把当前正前方设为 0 号墙中心、当前屏幕上方设为世界正上方（`V_des = I`），提示条消失。自动校准窗口为进入后 10 秒；超时未满足条件时隐藏提示，保留临时视角，可用手动方式校准。
  - **长按音量键（500ms）**：任意时刻（包括放大态，会先关闭放大）把当前虚拟前向水平投影最近的一面墙作为目标，校准到该墙中心并把水平线调平；用户保持自然平视时按下即可得到“正前方=墙面中心、画面水平”。
  - **注视「视角回正」牌 1.5 秒**：以该牌中心在虚拟房间中的已知方向为 `V_des` 做完整校准（`facingView(dir)` 无横滚）。因为牌位在墙顶，校准后该牌位于正中心；当视线回到自然平视时，正好面对该牌所在墙的中心且画面水平，不会把墙顶视角带偏。
  - 放大/退出等交互发生时取消尚未完成的自动校准，避免画面突然跳转；自动校准与手动校准都会输出 `HeadTracker` 日志（`full-pose calibrated by auto-stable / volume-key / recenter-plaque`）。
- **注视交互 `GazeController` + `OverlayLayer`**：
  - 射线从双眼中点沿头部前向出发，与照片卡片和所有牌位做精确射线-矩形相交，取最近命中。
  - 墙面态：命中照片 → 金色相框/外围描边高亮 + 视野中心 3D 公告板光标与进度环；持续注视同一目标 1.5 秒触发动作，移开视线立即清零。
  - 照片 → 1.5 秒 → 放大：面板固定在触发时视线前方 1.6m（世界锚定，转头可移开视线），加载 2048px 高清纹理；面板下方有「返回墙面」按钮，注视 1.5 秒回到墙面。
  - 放大态只命中返回按钮；系统返回键先关放大，再按一次退出头显。关闭放大（返回键/返回按钮/音量回正）后，第一眼仍停留的同一张照片会被暂时屏蔽停留累计（只高亮、不放大），必须移开视线或改看其他目标后才会重新累计，避免 1.5 秒后又被自动放大导致“按两次返回退出”不稳定。
  - 音量加/减键长按 500ms 任何状态都会触发完整姿态回正；短按不改变系统音量（头显内被消费）。
  - **退出牌/回正牌放在四面墙顶部**（回正左、右退出），因此任意朝向面对任意墙都能看到；回正牌副标题「注视 1.5 秒 · 音量键长按」。
  - 注视光标是位于视线命中距离处的 3D 公告板（约 3.2° 直径），按各眼真实眼位投影，左右眼融合为一个光标而不是重影。
  - 自动校准等待期间显示头锁定的 3D 提示条（相机前 1.6m、视野中心下方约 12°，800×112 贴图，双眼按各自 viewProj 投影）。

### 3.3 坐标约定与校准语义
- 以初始眼位为原点：+X 右、+Y 上、初始朝 −Z（0 号墙）。
- 墙序：0 = −Z 墙、1 = +X 墙、2 = +Z 墙、3 = −X 墙；墙中心方向分别为 `(0,0,−1)`、`(1,0,0)`、`(0,0,1)`、`(−1,0,0)`。
- 房间：5m × 5m，层高 2.8m，眼高 1.6m（相对眼位地板 −1.6、天花板 +1.2）。
- 照片安全区：离眼高处墙面中心 u∈[−2.15, 2.15]m、v∈[−1.05, +0.45]m；牌位中心 v=+0.70m，半宽 0.31m、半高 0.11m。
- 放大面板：中心在 `forward × 1.6m`，照片最大 0.92m × 0.70m 等比适配；返回按钮 0.56m × 0.15m，位于照片下方 0.09m 处。
- 回正后朝向：
  - 自动校准（`auto-stable`）→ 0 号墙中心、水平线调平。
  - 长按音量键（`volume-key`）→ 当前面对方向最近的那面墙中心、水平线调平。
  - 注视回正牌（`recenter-plaque`）→ 以该牌方向为当前视线基准，自然平视时面向该牌所在墙中心、水平线调平。

---

## 4. 目录结构

```text
albumPro/
├─ settings.gradle.kts / build.gradle.kts / gradle.properties
├─ gradlew / gradlew.bat / gradle/wrapper/
├─ app/
│  ├─ build.gradle.kts
│  └─ src/
│     ├─ main/
│     │  ├─ AndroidManifest.xml
│     │  ├─ java/com/storyforge/albumpro/
│     │  │  ├─ MainActivity.kt          普通模式：多选导入、网格、删除确认、校准对话框、进入头显
│     │  │  ├─ PhotoAdapter.kt          缩略图列表与缩略图异步加载缓存
│     │  │  ├─ HeadsetActivity.kt       横屏沉浸、常亮、传感器生命周期、DisplayListener、音量长按、返回
│     │  │  ├─ CalibrationStore.kt      镜片/双眼校准数据与持久化、畸变基准系数
│     │  │  ├─ data/PhotoRepository.kt  导入复制、缩略图、索引、删除、48 张上限
│     │  │  ├─ data/ImageDecodeUtil.kt  ImageDecoder 按尺寸/EXIF 安全解码
│     │  │  ├─ layout/RoomSpec.kt       房间/墙面/牌位/安全区几何常量
│     │  │  ├─ layout/WallLayout.kt     四面墙均衡分配与网格排布算法
│     │  │  ├─ gaze/GazeController.kt   注视命中、1.5s 停留、放大/返回/退出/回正状态机、防重复放大
│     │  │  ├─ sensor/HeadTracker.kt    低延迟姿态跟踪、完整姿态自动/手动校准、显示旋转轮询
│     │  │  ├─ sensor/OrientationMath.kt 四元数、显示旋转、完整姿态校准、facingView、最近墙选择
│     │  │  ├─ math/Vec3.kt
│     │  │  └─ render/
│     │  │     ├─ HeadsetRenderer.kt    GL 线程主循环：离屏双眼、畸变通道、FBO、帧率日志、校准分发
│     │  │     ├─ GlPrograms.kt         6 套着色器程序与 uniform 位置
│     │  │     ├─ GlUtil.kt             着色器编译、纹理上传/过滤、QuadVao
│     │  │     ├─ Mat4.kt               列主序矩阵、透视、眼位视图、模型矩阵
│     │  │     ├─ StereoWarpMath.kt     畸变/overscan 采样数学（纯 Kotlin，可单测）
│     │  │     ├─ EnvironmentLayer.kt   环境 cubemap 上传与天空盒绘制
│     │  │     ├─ EnvironmentCache.kt   环境原始数据磁盘缓存与预热
│     │  │     ├─ CorkEnvironment.kt    纯 Kotlin 软木房间六面生成器
│     │  │     ├─ PhotoLayer.kt         墙面卡片、高亮描边、放大卡片
│     │  │     ├─ PhotoTextureCache.kt  墙面/高清纹理异步加载、LRU、占位图
│     │  │     └─ OverlayLayer.kt       四面墙牌位、返回按钮、自动校准提示条、注视光标/进度环
│     │  └─ res/                        布局、主题、颜色、字符串、矢量图标
│     └─ test/java/com/storyforge/albumpro/
│        ├─ layout/WallLayoutTest.kt              11 用例
│        ├─ gaze/GazeControllerTest.kt            15 用例
│        ├─ sensor/OrientationMathTest.kt         9 用例
│        ├─ sensor/OrientationCalibrationTest.kt  6 用例
│        └─ render/CorkEnvironmentTest.kt         17 用例
│           render/Mat4Test.kt                     4 用例
│           render/StereoWarpMathTest.kt           8 用例
├─ dist/albumPro-debug.apk
└─ README.md
```

---

## 5. 安装方法与权限

### 安装
方式 A（推荐，USB 调试）：
```powershell
adb install -r E:\Project\claude\Storyforge\albumPro\dist\albumPro-debug.apk
```
方式 B：把 APK 传到手机，用文件管理器点击安装，按提示允许「安装未知应用」。debug 签名即可安装；若曾装过同包名不同签名的包，请先卸载旧包。

首次启动无需授予任何权限；添加照片时会打开系统文件选择器，选中照片后应用立即复制到私有目录，不需要相册/存储权限。

### 权限
- **没有危险权限/运行时权限**：不申请存储、相册、相机、麦克风、定位、网络（INTERNET）等权限。
- 系统选择器（SAF）只授予所选 URI 的临时读取权限，用于立即复制；不修改相册。
- 传感器（陀螺仪/加速度计）不需要权限；屏幕常亮用窗口 Flag，不需要 WakeLock 权限。
- APK 清单中可见一条 `com.storyforge.albumpro.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`：这是 AndroidX Core 自动注入的签名级私有权限，仅用于限制应用内部广播接收器，安装时自动授予、不弹窗。
- `uses-feature`：OpenGL ES 3.0 必需；陀螺仪/加速度计声明为可选（无旋转传感器时仍可进入，视角固定，可长按音量键/按返回键）。

---

## 6. 构建、测试与已验证项

### 构建命令
```powershell
# 运行全部 JVM 单元测试 + 构建 debug APK（缓存已齐后离线可用）
.\gradlew.bat --offline --no-daemon clean :app:testDebugUnitTest :app:assembleDebug

# 输出 APK 到交付目录
Copy-Item app\build\outputs\apk\debug\app-debug.apk dist\albumPro-debug.apk -Force
```
环境：Windows、JDK 21（`D:\DEVELOP\jdk`）、Android SDK Platform 34 / Build-Tools 34.0.0、Gradle 8.7、AGP 8.5.2、Kotlin 1.9.24。首次联网构建补齐了离线缓存缺失的传递依赖 `androidx.customview:customview:1.0.0`，之后 `--offline` 可完整构建。

### 已验证
- **干净离线构建成功**：`BUILD SUCCESSFUL`，产出 `dist/albumPro-debug.apk`（7,953,036 字节，SHA-256 见第 1 节）。
- **JVM 单元测试 70 项全部通过，0 失败 / 0 错误**：
  - `WallLayoutTest`（11）：1–48 张、随机/极端宽高比下不重叠、不出安全区、均衡分墙、确定性、顺序保持、超限抛异常。
  - `GazeControllerTest`（15）：射线命中、1.5s 停留触发/未满不触发/移开清零、放大面板几何、返回按钮、四面墙退出/回正牌、放大态屏蔽墙面目标、关闭放大后需移开视线/改看其他目标才能再次放大同一张照片。
  - `OrientationMathTest`（9）：ROTATION_90 物理例子、四种显示旋转+多偏航角回正后前向为 (0,0,−1)、视角矩阵正交、行列式 +1。
  - `OrientationCalibrationTest`（6）：`facingView`（0 号墙为单位矩阵、各方向无横滚且正交）、完整姿态校准捕获瞬间等于期望视角、校准后相对转头在虚拟世界中的方向/上方正确、`worldUpInDisplay` 区分横屏正立/竖拿侧转/平放、`nearestCardinalWallDirection` 选最近墙与近垂直回退、`rawCameraToWorld`+`yawOnlyView` 与旧 `viewRotation` 等价。
  - `CorkEnvironmentTest`（17）：六面尺寸/alpha、GL 方向映射与采样、六面材质分类、颜色统计、线脚行带、确定性；1024 生成桌面实测约 0.5 秒。
  - `Mat4Test`（4）：透视、左右眼视差符号、模型矩阵、视图旋转转换。
  - `StereoWarpMathTest`（8）：默认 overscan、任意偏移下光轴中心采样 (0.5,0.5)、全部参数范围四角不越界、零畸变近线性、畸变边缘增量、红/绿/蓝色差顺序、对称性。
- **GLSL 实编译校验**：把 `GlPrograms.kt` 中 6 套着色器（env / photo / overlay / outline / cursor / distortion）放入无头 Chrome WebGL2（ANGLE，GLSL ES 3.00）编译并链接，6/6 成功，active uniform 与 `GlResources` 中名称一致（本版未改着色器代码）。
- **Android Lint**：`lintDebug` 0 errors，7 条告警（固定横竖屏、API 33 属性、recyclerview 新版本提示、dataExtractionRules、mipmap-anydpi-v26 等原型可接受项）。
- **APK 校验**：`apksigner verify` 通过（v2 签名，Android Debug 证书）；`aapt2 dump badging/xmltree` 确认包名、版本、minSdk 28 / targetSdk 34、`glEsVersion 0x00030000`、两个 Activity 与横竖屏设置正确。
- **真机实测记录（上一构建，已通过 adb 验证）**：设备 `23117RK66C`（Android 16 / API 36，显示 override 1080×2400、密度 420）
  - 定位并修复首版闪退：`HeadsetActivity.onCreate` 在 DecorView 创建前调用 `window.insetsController` 导致 NPE；修复后进入头显不再崩溃。
  - 头显页持续渲染：`surface=2400x1080`、`eyeFBO=1200x1080`、每 2 秒日志 `fps=60.0–61.6`；软木房间、牌位、光标、放大/返回按钮画面正常输出。
  - 返回键：放大态按一次返回关闭放大并停留在头显页（`zoom=on→off`，等待 5 秒保持 off，不自动重复放大）；再按一次返回退出到 MainActivity。
  - 音量键：`input keyevent --duration 900 24` 触发 `volume long-press recenter`，放大态随即 `zoom=off`，仍停留头显页；短按不触发。
  - 普通页：校准对话框（默认 63.0mm/+0%/+0%/75°/100%，按钮可见）、删除确认对话框（取消后仍 1 张照片）均正常；无崩溃缓冲区记录。

### 未验证（需本版真机验收）
- **本版完整姿态校准/自动校准未在真机运行**（手机在安装前断开）。70 项 JVM 单测覆盖了校准数学与筛选逻辑，但自动校准触发时机、提示条视觉、长按音量键与回正牌校准后的实际体感（尤其“正常平视=墙面中心、无需低头”）需要按第 8 节验证。
- 真机 GPU 驱动下的其他机型差异、不同盒子透镜畸变/双眼对位、系统文件选择器各厂商差异、锁屏/来电/分屏等边界。

---

## 7. 内存与纹理处理说明

| 资源 | 规格 | 内存策略 |
| --- | --- | --- |
| 原图副本 | 用户所选原图 | 存 `filesDir/photos/<id>.orig`，列表不加载原图 |
| 缩略图 | 长边 360px JPEG | 列表 LRU 32 MB，双线程解码 |
| 墙面照片纹理 | 长边 512px RGBA + mipmap，各向异性 8x | 后台单线程解码；GL 线程每帧最多上传 4 张；LRU 预算 64 MiB；上传后立即 recycle Bitmap；LRU 淘汰自动 `glDeleteTextures` |
| 放大高清纹理 | 长边 2048px RGBA + mipmap | 只为当前放大的 1 张加载；退出放大立即删除；未就绪时先用 512 墙面纹理/占位图 |
| 软木环境 | 1024×1024×6 RGBA cubemap | 首次生成后写磁盘缓存（约 25 MB），之后读取；GPU 约 25 MB，无 mipmap；主页面启动时后台预热 |
| 占位图 / 牌位 / 返回按钮 / 校准提示条 | 256²、640×228、640×172、800×112 | 各一张，带 mipmap；极小 |
| 眼睛 FBO | 单张 RGBA8 颜色 + DEPTH24，最大边 ≤1280px | 左右眼复用同一 FBO；1080p 约 960×1080；2400×1080 屏幕实测 FBO 1200×1080 |
| 排序/布局 | 48 张以内 | 仅进入头显时计算一次；环境不重建 |

最坏情况下（48 张 1:1 方形照片 + 一张 2048 方形放大图 + 环境 + FBO）显存/纹理占用约 120–130 MB；典型 4:3 照片约 90–105 MB。清单声明 `largeHeap=true`，并在上传后立即释放 Bitmap 原生内存。照片上限 48 张，超出在普通模式直接阻止并提示；不提供分页或第二组墙。

---

## 8. 真机 + 头显盒子验收步骤

准备：Android 9 及以上、支持 OpenGL ES 3.0 且带陀螺仪/加速度计的手机；Cardboard 类带双透镜的手机头显盒子；可选 USB 调试与电脑（查看 logcat）。

**安装最新版**：`adb install -r dist\albumPro-debug.apk`（或手机端点击安装覆盖旧版；旧照片与校准参数会保留）。

1. **启动与普通模式**
   - 启动「照片上墙」，确认普通页面、计数与按钮可见，无权限弹窗。
   - 多选添加几类照片（竖图、横图、EXIF 旋转图）；超过 48 张时被阻止/提示；删除一张后相册原图仍在。点「×」应出现确认框。

2. **校准对话框**
   - 点「校准」，确认默认值：瞳距 63.0 mm、水平 0%、垂直 0%、FOV 75°、畸变 100%。确认说明文字包含「自动校准 / 长按音量键 / 视角回正牌」新说明；可先保持默认。

3. **进入头显（先空手/不戴）**
   - 点「进入头显模式」。预期：立即横屏全屏；左右两幅画面；中央下方出现提示条「自动校准中：请正视前方并保持不动」。
   - 若手机**竖着拿或平放**，提示条会保持等待（不会乱校准）；手动转成横屏、屏幕竖立朝自己并保持约 1 秒后，提示条消失，房间应变为**正对 0 号墙中心且画面水平**，即使之前默认视角朝天花板/侧转也应被纠正。
   - 若此前画面朝天花板/侧转：可在戴好头显后，保持自己认为“自然平视”的姿势，**长按音量加或音量减 0.5 秒**，画面应立即校准为最近一面墙的中心、水平线调平；也可注视任意墙顶「视角回正」牌 1.5 秒校准。

4. **放入头显盒子：自动校准**
   - 从普通页面点「进入头显模式」后，把手机横屏放入盒子并戴好（顶部朝左/朝右均可），正视前方、保持不动约 1 秒。提示条应消失，视野正对 0 号墙中心，照片墙水平、无需低头或抬头补偿。
   - 若进入后超过约 10 秒提示条已消失但视角仍不满意（可能戴好前已提前触发过自动校准，或手机在盒中倾角过大未满足自动条件），直接做一次**长按音量键 0.5 秒**（保持自然平视）或**注视墙顶「视角回正」牌 1.5 秒**重新校准。

5. **环视与横竖屏方向**
   - 缓慢左右转头 360°、上下看：依次看到四面墙及地板/天花板；向右转看到右手边墙，向上看看到天花板；无明显延迟、不侧转/不镜像。
   - 若把手机在盒子平面内翻转 180° 放入（系统支持 `sensorLandscape` 时）：应自动切到另一横屏方向，转头方向仍正确；若不满意，长按音量键或注视回正牌再校准一次。
   - 对比竖拿/横拿：竖着拿手机时因内容仍为横屏，自动校准会等待（这是有意的），放入盒子横屏后才会自动对齐。

6. **照片排布随数量变化**
   - 用 1 张、4 张、约 10 张、约 24 张、48 张照片分别进入（每次退出增删后再进）：照片均衡分布于四面墙，增多时网格加密，不重叠、不出安全区、不压牌位、比例不变形。

7. **注视高亮、1.5 秒放大与返回**
   - 注视照片：金色相框 + 外围描边高亮，光标进度环增长；不到 1.5 秒移开则清零。
   - 持续 1.5 秒进入放大：高清照片面板固定在世界前方，转头不移；下方有「返回墙面」。
   - 注视「返回墙面」1.5 秒回到墙面。回到墙面后第一眼仍在这张照片上时只高亮、不累计进度；需移开视线/改看其他目标后再看它才会再次放大（避免自动重复放大）。
   - 系统返回键：放大态第一次按回墙面；墙面态再按一次退出头显。若放大态关闭后等待数秒再按第二次，也应正常退出（防重复放大生效）。

8. **手动校准与退出牌（重点验收）**
   - **长按音量键校准**：在任意墙面/朝向，保持自然平视，长按音量加或减约 0.5 秒；预期画面切到最近一面墙的中心、水平线调平；放大态下也会关闭放大并校准。短按不应改变系统音量。
   - **注视回正牌校准**：面向任意一面墙，注视墙顶左侧「视角回正」牌 1.5 秒；触发瞬间该牌来到视野中心（房间同时被调平）；然后把视线放回自然平视，应正对**这面墙的中心**、画面水平；无需低头/抬头补偿，也没有侧转。
   - 四面墙顶都应同时存在「视角回正」（左）与「退出头显」（右）；任意朝向下至少一面墙的牌位可见或稍转即可见。
   - 注视当前墙顶右侧「退出头显」1.5 秒：回到普通页面。放大态下牌位不参与命中；用系统返回/音量长按退出或回正。

9. **畸变预校正与双眼校准（镜片参数）**
   - 透过镜片看相框/墙线：仍明显外鼓 → 退出后把「桶形畸变预校正强度」调高（>100%）；边缘过度压缩 → 调低（<100%）。
   - 双眼重影/难融合：调瞳距与水平偏移；画面整体偏上/偏下：调垂直偏移；视野过小/裁切：调 FOV。保存后重新进入头显生效。
   - 中心光标应融合成单个光标/进度环，无明显双重光标。

10. **性能与日志（可选，USB 调试）**
    ```powershell
    adb logcat -c
    adb logcat -s HeadsetRenderer HeadTracker HeadsetActivity
    ```
    - 进入头显：`surface=... eyeFBO=...`，每约 2 秒 `fps=... zoom=off/on`（60Hz 屏应接近 60）。
    - 校准：应看到 `HeadTracker: full-pose calibrated by auto-stable ...`（自动）或 `... by volume-key ...` / `... by recenter-plaque ...`；显示旋转变化时有 `displayRotation -> 90/270`；自动超时会有 `auto-calibration window expired`。若自动未触发，请把 logcat 片段反馈以便调整阈值。

11. **异常与兼容性**
    - Home/锁屏再回来：应恢复渲染并重新进入自动校准流程，无崩溃。
    - 无旋转/陀螺仪传感器设备：进入头显弹出提示，画面固定，按系统返回键退出。

---

## 9. 已知限制

1. **验证范围**：闪退修复、基础头显渲染、60fps、返回键关闭放大/退出、音量长按触发回正已在 RedMagic 真机（Android 16）上通过 adb 验证；**本版完整姿态自动/手动校准尚未在真机安装运行**（手机断开），其数学/筛选逻辑由 70 项 JVM 单测覆盖，实际体感与阈值仍需真机确认。不同盒子的透镜畸变、双眼对位和陀螺仪噪声需要实际微调。
2. **3DoF 旋转跟踪**：只看方向，不做位置追踪；环境层假设眼位固定在房间中心，因此房间烘焙为 cubemap。
3. **自动校准的触发条件**：进入头显后 10 秒内，需“屏幕上方大致朝上（约 49° 内）”且角速度 < 约 4.6°/s 持续 0.9 秒才会自动校准；竖拿/平放/大角度倾斜时不会触发（提示条等待至 10 秒后隐藏），此时请用音量键或回正牌手动校准。自动校准每次进入只执行一次；若戴好前已提前触发，戴好后按一次音量键/回正牌重新校准即可。交互（放大/退出）会取消未完成的自动校准。
4. **完整姿态回正语义**：校准基准包含按下/注视瞬间的朝向——长按音量键设为“最近墙中心+水平”，注视回正牌设为“该牌方向无横滚”（之后自然平视面对该牌所在墙中心）。若校准时头部明显歪斜，虚拟水平会按当时屏幕上方定义，请保持自然平视再触发。
5. **偏航漂移**：使用 `GAME_ROTATION_VECTOR`（无磁力计），长时间使用会缓慢漂移；重新用音量键/回正牌校准即可。磁力计在室内易受干扰，故未启用。
6. **畸变系数非按盒标定**：默认 k1=0.25、k2=0.10、chroma=0.0015，强度可 0–150%；不含暗角补偿或按盒 QR 标定。
7. **照片上限 48 张**：单组照片墙，无分页/多房间/多相册。
8. **纹理与清晰度权衡**：墙面 512px、FBO 最大边 1280px（实测 2400×1080 屏幕使用 1200×1080）；高分屏上可能略软；放大高清 2048px 异步加载，刚放大前约 0.1–0.3 秒可能暂显低分辨率；极端宽高比图片夹到 [0.2, 5] 可能轻微拉伸。
9. **放大态交互**：放大时退出/回正牌不参与命中，需先返回墙面（注视返回按钮或系统返回）或长按音量键；关闭放大后同一照片需先移开视线才能再次累计放大。系统返回墙面态直接退出头显，放大态第一次回墙面、第二次退出。
10. **音量键被消费**：头显页面内短按音量键不调系统音量；长按 500ms 触发完整姿态回正。安静环境中可能难以触达手机音量键的盒子，建议使用墙面「视角回正」牌。
11. **刘海/挖孔与横屏方向**：`shortEdges` 铺满挖孔区，横屏挖孔可能遮挡某眼最外侧一小条；`sensorLandscape` 反向横屏取决于系统旋转设置，若被系统锁定则按顶部朝左放入；本版已每帧轮询真实 Display 旋转，但若系统保持错误横屏方向，手动校准无法修正轴向互换，需要反馈日志。
12. **镜片参数即时性**：普通页面的瞳距/偏移/FOV/畸变滑块下次进入头显生效；姿态校准在头显内立即生效。
13. **原型范围**：debug 签名 APK（非上架 release，不含混淆/加固）；仅中文；照片副本仅存私有目录，卸载或清除数据丢失；无网络、无云同步、无编辑/剪辑/AI。

---

## 10. 关键文件索引

- 入口与页面：`MainActivity.kt`、`HeadsetActivity.kt`、`render/HeadsetRenderer.kt`
- 立体与畸变：`render/GlPrograms.kt`、`render/StereoWarpMath.kt`、`render/Mat4.kt`
- 环境层：`render/CorkEnvironment.kt`、`render/EnvironmentCache.kt`、`render/EnvironmentLayer.kt`
- 照片层与排布：`render/PhotoLayer.kt`、`render/PhotoTextureCache.kt`、`layout/WallLayout.kt`、`layout/RoomSpec.kt`
- 注视与界面层：`gaze/GazeController.kt`、`render/OverlayLayer.kt`
- 姿态与校准：`sensor/HeadTracker.kt`、`sensor/OrientationMath.kt`、`CalibrationStore.kt`
- 单元测试：`app/src/test/java/com/storyforge/albumpro/**`（70 项）
