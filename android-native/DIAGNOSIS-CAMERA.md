# 澎湃OS 3 摄像头闪退 · 诊断报告

> **状态：假设，未证实。** 本机无设备连接（`adb devices` 为空），拿不到 logcat，
> 因此无法建立"能变红"的复现循环。按 `diagnosing-bugs` 规范，
> 在没有 tight loop 时不得把任何推测说成根因。本文给出的是**可证伪的排序假设**
> 和**验证方法**，需你在真机上按顺序排除。

## 现象摘要

打开系统相机或调用摄像头的应用 → **能看到画面** → 随即立即闪退。

**"能看到画面"是关键证据**：说明相机权限已授予、CameraX 已成功 `bindToLifecycle`、
预览流已建立。故障发生在**预览启动之后**的第一批帧上，而不是权限或打开阶段。

## 一、按概率排序的假设（每条都可证伪）

### H1 · HyperOS 3 系统层相机缺陷（若系统相机也闪退，优先级最高）

**依据（有外部证据）**：澎湃OS 3 已知存在多起相机相关故障：
- 小米 15 / OS3.0.9.0.WOCEUXM：特定系统语言环境下打开相机导致崩溃重启，
  原因为后台文本编码错误，官方已云控修复；
- 小米 15 / HyperOS 3.0.7.0：更新说明明确写有"修复相机概率性闪退"；
- 小米 17 Ultra / 3.0.306.0：修复相机卡顿与冻结。

**预测**：**系统自带相机也闪退**，且与我们的 APK 无关；安全模式下仍复现。

**验证方法**：
1. 打开**系统自带相机**，等 10 秒 —— 若同样闪退，H1 成立概率大幅上升
2. 设置 → 应用管理 → 相机 → 清除数据/缓存 → 重启 → 再试
3. 设置 → 我的设备 → 全部参数 → 连点"OS 版本"进入 CIT 诊断 → 相机硬件检测
4. 检查是否有待安装的系统更新（3.0.7.0 之后的相机修复版本）
5. 安全模式（长按关机 → 安全模式）下测试相机

**若 H1 成立**：改我们的代码无用，应升级系统或等待官方修复。

---

### H2 · 第一帧调用 `NativeBridge.process()` 时 native 层崩溃（若只有本应用闪退，最可能）

**代码依据**：`FrameAnalyzer.analyze()` 第 48 行直接调用 external 方法：

```kotlin
val out = NativeBridge.process(rgb, w, h)   // 无 catch
```

而 `NativeBridge.init` 里 `System.loadLibrary("tlg-native")` 用 `runCatching` 包裹，
**加载失败时 `loaded=false`，但 external 方法仍会被调用** → `UnsatisfiedLinkError`
是 `Error` 而非 `Exception`，`try/finally` 捕获不到 → 进程终止。

即使 so 加载成功，native 侧 `analyzeTrack()` 每帧做多次堆分配与泛洪，
若在特定 YUV 数据下越界，会触发 SIGSEGV —— Java 层完全无法捕获。

**预测**：
- 闪退发生在**预览出现后的第一帧**（时间上高度吻合"随即立即"）
- logcat 出现 `UnsatisfiedLinkError` 或 `signal 11 (SIGSEGV)` / `libc: Fatal signal`
- 关闭"图像分析"（只保留预览）后不再闪退

**验证方法**：
1. `adb logcat | grep -i -E "tlg-native|FATAL|SIGSEGV|UnsatisfiedLink"`
2. 装一个只开预览、不设 Analyzer 的对照包（我可以打一个）
3. 看闪退前是否出现画面（有画面 = 第一帧崩溃，与现象吻合）

---

### H3 · YUV_420_888 平面越界（机型相关，中等概率）

**代码依据**：`FrameAnalyzer.yuvToRgb()` 直接按 `rowStride` 索引：

```kotlin
val yBytes = ByteArray(yBuf.remaining())
val y = yBytes[yOff + i]        // yOff = j * rowStride
val u = uBytes[uvRow + (i / 2) * uPix]
```

部分机型（含国产定制 ROM）的 plane buffer `remaining()` 可能小于
`rowStride × height`，或 U/V 平面交错方式特殊，导致 `ArrayIndexOutOfBoundsException`。

**预测**：只在特定机型/特定分辨率下闪退；logcat 出现
`java.lang.ArrayIndexOutOfBoundsException` 且栈顶为 `FrameAnalyzer.yuvToRgb`。

**验证方法**：日志中定位异常栈；对照打印三平面的 `rowStride / pixelStride / bufferSize`。

---

### H4 · CameraX `bindToLifecycle` 或权限被系统回收时无异常保护（中等概率）

**代码依据**：`MainActivity.kt` 第 180–193 行：

```kotlin
LaunchedEffect(hasCam) {
    val provider = ProcessCameraProvider.getInstance(context).get()
    ...
    provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
}
```

**无 try/catch**。澎湃OS 的"隐私水印""应用锁""后台相机保护"可能在启动瞬间
撤销相机权限；或被其他应用（微信视频、扫码）占用相机 →
`CameraAccessException` / `SecurityException` / `IllegalStateException` 直接抛出。

**预测**：logcat 出现 `CameraAccessException` 或 `CameraX` 相关 `IllegalStateException`；
关闭后台所有相机应用后不再闪退。

**验证方法**：任务管理器清空后台 → 重试；检查设置 → 隐私保护 → 权限管理中
本应用的相机权限是否为"每次询问"；关闭"特殊权限"里的悬浮窗/应用锁后再试。

---

### H5 · Compose 状态从后台线程写入（低概率，但可解释偶发）

**代码依据**：`callback` 在 `Executors.newSingleThreadExecutor()` 线程执行，
回调内直接写 `box = r`、`level = newLevel` 等 `mutableStateOf`。

**预测**：logcat 出现 Compose snapshot 线程相关异常；UI 卡顿或状态错乱后才崩。

**验证方法**：日志中查 `IllegalStateException` 与 Compose/Snapshot 字样。

---

## 二、需要排查的关键信息与验证方法

| # | 关键信息 | 为什么重要 | 怎么拿 |
|---|---|---|---|
| 1 | **系统相机是否也闪退** | 一票否决项：是则属 ROM 层，改代码无效 | 直接打开系统相机；安全模式复测 |
| 2 | **机型 + 精确系统版本** | 已知问题绑定具体版本（如 OS3.0.9.0.WOCEUXM） | 设置 → 我的设备 → 全部参数 → OS 版本（连点可看详细版本号） |
| 3 | **应用版本与来源** | 确认装的是 v1.0.0-native debug 包 | 设置 → 应用管理 → 跑道守卫 → 应用版本；或本页 Release |
| 4 | **权限设置** | 澎湃OS 有"仅本次允许""每次询问"等特殊状态 | 设置 → 隐私保护 → 权限管理 → 相机 → 本应用；同时检查"特殊权限" |
| 5 | **最近更新** | 系统更新常引入相机回归 | 设置 → 我的设备 → 系统更新记录；回想闪退是否始于某次更新 |
| 6 | **崩溃日志（最关键）** | 直接定位 H1–H5 | USB 调试 + `adb logcat -b crash`；或本版新增的"导出诊断日志" |
| 7 | **相机占用情况** | 微信/扫码/录屏可能占用相机 | 清空后台；关闭"全域智能互联"等常驻扫描 |
| 8 | **是否首次启动** | 首次启动权限流程与后续不同 | 清除本应用数据后重装对比 |
| 9 | **存储空间** | 极低空间会导致相机处理失败 | 设置 → 存储，保持 3–5 GB 可用 |
| 10 | **不同分辨率/前后置** | 可区分 H3 | 若提供切换开关，试前置/不同清晰度 |

### 抓日志的最简命令

```bash
# 连接手机后，先清空日志，再复现闪退，然后导出
adb logcat -c
adb logcat -b crash -b main | grep -iE "tlg-diag|tlg-native|FATAL|SIGSEGV|UnsatisfiedLink|CameraX|CameraAccessException|ArrayIndexOutOfBounds"
```

本版已内置 `[TLG-DIAG]` 前缀日志，可用它直接定位崩溃发生在哪个阶段。

## 三、最可能的根因判断（待日志证实）

分两种情况，取决于 H1 的验证结果：

**若系统相机也闪退** → **根因在 HyperOS 3 ROM 层**，与我们的应用无关。
已知该版本存在多起相机崩溃并在后续更新中修复。此时应升级系统/清除相机数据，
改代码无效。

**若只有跑道守卫闪退** → **最可能是 H2：相机预览启动后第一帧调用
`NativeBridge.process()` 时 native 层崩溃或 so 未加载**。
理由是时间线高度吻合（"看到画面后随即立即"= 第一帧），
且当前代码对该调用**没有任何异常保护**；相比之下权限/绑定阶段的问题
会在画面出现之前就失败，与现象矛盾。

## 四、本版采取的防御性措施（不依赖根因确认）

见提交记录。核心是把"第一帧崩溃"这条路彻底堵住：

1. native 库未加载时**熔断**，不再调用 external 方法
2. 帧分析全程 `catch (Throwable)`，异常时降级为规则通路并记日志
3. YUV 平面访问加边界检查，越界时跳过该帧而非崩溃
4. CameraX 绑定加异常保护，失败时显示中文提示而非闪退
5. 回调切回主线程，消除 Compose 跨线程写入
6. 新增 `[TLG-DIAG]` 日志与"导出诊断日志"入口

这些修复本身是正确且无害的，即使最终根因是 ROM 层，也能避免我们的应用
成为"压垮骆驼的最后一根稻草"。

## 五、需要你提供的信息（按优先级）

1. **系统相机是否也闪退**（是/否）—— 这一条决定后面所有方向
2. **机型 + 完整系统版本号**
3. **崩溃日志**（用上面的 adb 命令，或本版"导出诊断日志"）
4. 闪退是否"必现"，还是偶发
