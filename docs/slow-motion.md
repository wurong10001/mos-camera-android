# 慢动作：能力分层与回退决策表

Android 的慢动作不是"有或没有"，而是每台设备硬件各不相同的档位。所以实现按固定
阶梯判定，任何一档失败都向下回退，最终保证**所有 arm64 设备都能录，只是倍数不同**。

播放统一编码为 30fps，慢放倍数 = 采集帧率 / 30。

## 决策表

| 档 | 判定条件 | 采集 | 输出 | 回退触发条件 |
|---|---|---|---|---|
| T0 | `REQUEST_AVAILABLE_CAPABILITIES` 含 `CONSTRAINED_HIGH_SPEED_VIDEO`，且某个 `getHighSpeedVideoSizes()` 尺寸的 `getHighSpeedVideoFpsRangesFor(size)` 上下界都 ≥ 240 | 240fps | 8× | 会话创建抛异常 / `onConfigureFailed` / `setRepeatingBurst` 失败 |
| T1 | 同上，但只有 ≥120 的档位 | 120fps | 4× | 同上 |
| T2 | 无高速能力，或高速会话失败 | 60fps（普通会话） | 2× | 普通会话创建失败 |
| T3 | 兜底 | 30fps | 1× | 无（最差也能存成普通视频） |

## 分辨率选择顺序

高速档按固定优先级尝试，只有出现在 `getHighSpeedVideoSizes()` 里**并且**该尺寸的
帧率区间满足要求时才采用：

`1280×720 → 640×480 → 1920×1080 → 1280×960 → 1440×1080 → 1920×1088`

普通档（T2/T3）：`1920×1080 → 1280×720 → 640×480`，取第一个 `getOutputSizes(MediaRecorder.class)`
支持的尺寸。

## 必须遵守的约束

1. **高速会话必须是 `CameraConstrainedHighSpeedCaptureSession`**，普通
   `createCaptureSession` 拿不到 240fps。
2. **请求必须走 `createHighSpeedRequestList` + `setRepeatingBurst`**，
   `setRepeatingRequest` 在高速会话上无效。
3. **预览与录制 Surface 分辨率、格式必须一致**，否则会话创建直接失败。
4. **`CONTROL_AE_TARGET_FPS_RANGE` 必须锁在采集帧率**（如 `[240,240]`），否则 HAL
   会按别的档位跑。
5. **AE / AWB 必须锁定**（`CONTROL_AE_LOCK`、`CONTROL_AWB_LOCK`）：高速会话运行中
   不能重新测光，不锁会掉帧甚至开会话失败。
6. **镜头朝向要查 `LENS_FACING`**，`getCameraIdList()` 的第一个不一定是后摄。

## 慢放是怎么实现的

`MediaCodec` 会保留输入帧的 `presentationTimeUs`，所以**把编码器设成 30fps 并不会让
画面变慢**——那只是普通速度加丢帧。真正的慢放在 mux 阶段做：写 sample 之前把
`presentationTimeUs` 乘以慢放倍数，时间轴被拉长，文件就是 8× 慢动作，且时间戳仍然
单调递增，`MediaMuxer` 不会报错。

码率按分辨率给基数（720p 12Mbps / 1080p 20Mbps / 更低 6Mbps），再按倍数每档 +2Mbps，
否则高帧率素材慢放后运动细节会糊。

## 已知限制

- 高速会话通常**不带音频轨**，慢动作文件默认无声。
- 少数设备 HAL 声称支持高速、实际 `onConfigureFailed`，只能靠运行时回退处理。
- 部分机型 240fps 是降采样/插值产物，锐度不如原生，API 查不出来。
- 高速会话期间**不能变焦/对焦**，UI 上不应暴露这些操作。
