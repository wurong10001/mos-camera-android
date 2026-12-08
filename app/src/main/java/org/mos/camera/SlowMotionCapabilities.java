package org.mos.camera;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaRecorder;
import android.util.Range;
import android.util.Size;

/**
 * Decides how much slow motion this device can actually record.
 *
 * <p>High speed capture is a per device hardware feature, so the recorder works
 * through a fixed ladder instead of assuming 240fps:
 *
 * <ol>
 *   <li>240fps in a constrained high speed session (iOS-like 8x)</li>
 *   <li>120fps in a constrained high speed session (4x)</li>
 *   <li>60fps in a normal session (2x)</li>
 *   <li>30fps, no slow motion (1x)</li>
 * </ol>
 *
 * <p>The output is always encoded for {@link #PLAYBACK_FPS}, so the slow down
 * factor is {@code captureFps / PLAYBACK_FPS} and the user interface can honestly
 * say which factor this device offers.
 */
public final class SlowMotionCapabilities {
    public static final int PLAYBACK_FPS = 30;

    /** Preferred high speed sizes, tried in order. */
    private static final Size[] HIGH_SPEED_SIZES = {
            new Size(1280, 720), new Size(640, 480), new Size(1920, 1080),
            new Size(1280, 960), new Size(1440, 1080), new Size(1920, 1088)
    };

    /** Preferred sizes for the plain (non high speed) fallback. */
    private static final Size[] NORMAL_SIZES = {
            new Size(1920, 1080), new Size(1280, 720), new Size(640, 480)
    };

    public final boolean highSpeed;
    public final int captureFps;
    public final Size size;
    public final int slowFactor;
    public final String reason;

    private SlowMotionCapabilities(boolean highSpeed, int captureFps, Size size, String reason) {
        this.highSpeed = highSpeed;
        this.captureFps = captureFps;
        this.size = size;
        this.slowFactor = Math.max(1, Math.round((float) captureFps / PLAYBACK_FPS));
        this.reason = reason;
    }

    public static SlowMotionCapabilities probe(CameraCharacteristics characteristics) {
        StreamConfigurationMap map = characteristics.get(
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) {
            return new SlowMotionCapabilities(false, 30, null, "设备没有输出配置");
        }
        if (!supportsHighSpeed(characteristics)) {
            return fallback(map, "不支持 CONSTRAINED_HIGH_SPEED_VIDEO");
        }
        Size[] sizes = map.getHighSpeedVideoSizes();
        if (sizes == null || sizes.length == 0) {
            return fallback(map, "高速会话没有可用分辨率");
        }
        Size size240 = pickSize(map, sizes, 240);
        if (size240 != null) {
            return new SlowMotionCapabilities(true, 240, size240, "高速会话 240fps");
        }
        Size size120 = pickSize(map, sizes, 120);
        if (size120 != null) {
            return new SlowMotionCapabilities(true, 120, size120, "高速会话 120fps");
        }
        return fallback(map, "高速会话只有 60fps 以下的档位");
    }

    /** True when at least one profile of this device qualifies for slow motion. */
    public boolean isSlowMotion() {
        return slowFactor > 1;
    }

    public String describe() {
        if (size == null) {
            return "不支持慢动作（" + reason + "）";
        }
        return captureFps + "fps / " + size.getWidth() + "x" + size.getHeight()
                + " → " + slowFactor + "x 慢放（" + reason + "）";
    }

    private static boolean supportsHighSpeed(CameraCharacteristics characteristics) {
        int[] capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (capabilities == null) {
            return false;
        }
        for (int capability : capabilities) {
            if (capability
                    == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) {
                return true;
            }
        }
        return false;
    }

    /**
     * A size listed by {@link StreamConfigurationMap#getHighSpeedVideoSizes()} is not
     * enough: the frame rate has to be confirmed for that exact size.
     */
    private static Size pickSize(StreamConfigurationMap map, Size[] supported, int wantedFps) {
        for (Size preferred : HIGH_SPEED_SIZES) {
            for (Size candidate : supported) {
                if (!candidate.equals(preferred)) {
                    continue;
                }
                Range<Integer>[] ranges = map.getHighSpeedVideoFpsRangesFor(candidate);
                if (ranges == null) {
                    continue;
                }
                for (Range<Integer> range : ranges) {
                    if (range.getUpper() >= wantedFps && range.getLower() >= wantedFps) {
                        return candidate;
                    }
                }
            }
        }
        return null;
    }

    private static SlowMotionCapabilities fallback(StreamConfigurationMap map, String reason) {
        Size[] videoSizes = map.getOutputSizes(MediaRecorder.class);
        Size size = null;
        for (Size preferred : NORMAL_SIZES) {
            for (Size candidate : videoSizes) {
                if (candidate.equals(preferred)) {
                    size = candidate;
                    break;
                }
            }
            if (size != null) {
                break;
            }
        }
        if (size == null && videoSizes != null && videoSizes.length > 0) {
            size = videoSizes[0];
        }
        return new SlowMotionCapabilities(false, 60, size, reason + "，退化为 60fps 普通录制");
    }
}
