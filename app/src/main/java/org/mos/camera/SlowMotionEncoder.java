package org.mos.camera;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Encodes the high speed camera stream into an H.264 file that already plays back in
 * slow motion.
 *
 * <p>MediaCodec keeps the presentation timestamps of the input frames, so simply
 * asking for a 30fps encoder does <em>not</em> slow anything down. The slow down is
 * applied here, while muxing: every sample timestamp is multiplied by the slow motion
 * factor, which stretches a real time 240fps clip into an 8x slower 30fps clip with a
 * monotonically increasing timestamp sequence.
 */
public final class SlowMotionEncoder {
    private static final String TAG = "MosCameraSM";
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final int IFRAME_INTERVAL_SECONDS = 1;

    private final File output;
    private final int width;
    private final int height;
    private final int slowFactor;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

    private MediaCodec codec;
    private MediaMuxer muxer;
    private Surface inputSurface;
    private Thread drainThread;
    private volatile boolean running;
    private boolean muxerStarted;
    private int trackIndex = -1;
    private RuntimeException drainFailure;

    public SlowMotionEncoder(File output, int width, int height, int slowFactor) {
        this.output = output;
        this.width = width;
        this.height = height;
        this.slowFactor = Math.max(1, slowFactor);
    }

    /** Prepares the encoder and returns the surface the camera has to render into. */
    public Surface prepare() throws IOException {
        int bitRate = bitRateFor(width, height, slowFactor);
        MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, SlowMotionCapabilities.PLAYBACK_FPS);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, IFRAME_INTERVAL_SECONDS);

        codec = MediaCodec.createEncoderByType(MIME);
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        inputSurface = codec.createInputSurface();
        muxer = new MediaMuxer(output.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        codec.start();
        running = true;
        drainThread = new Thread(this::drainLoop, "slow-motion-muxer");
        drainThread.start();
        return inputSurface;
    }

    /** Stops the drain thread, finishes the file and returns it. */
    public File finish() {
        running = false;
        if (drainThread != null) {
            try {
                drainThread.join(2000);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            drainThread = null;
        }
        if (drainFailure != null) {
            Log.e(TAG, "Drain failed", drainFailure);
        }
        releaseCodec();
        closeMuxer();
        return output;
    }

    /** Aborts encoding and deletes the partially written file. */
    public void cancel() {
        running = false;
        if (drainThread != null) {
            drainThread.interrupt();
            drainThread = null;
        }
        releaseCodec();
        closeMuxer();
        if (output.exists() && !output.delete()) {
            Log.w(TAG, "Could not delete " + output);
        }
    }

    private void drainLoop() {
        try {
            while (running) {
                int index = codec.dequeueOutputBuffer(bufferInfo, 10_000);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue;
                }
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    startMuxer(codec.getOutputFormat());
                    continue;
                }
                if (index < 0) {
                    continue;
                }
                writeSample(index);
                codec.releaseOutputBuffer(index, false);
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        } catch (RuntimeException exception) {
            drainFailure = exception;
        }
    }

    private void writeSample(int index) {
        if (!muxerStarted || bufferInfo.size == 0) {
            return;
        }
        ByteBuffer buffer = codec.getOutputBuffer(index);
        if (buffer == null) {
            return;
        }
        buffer.position(bufferInfo.offset);
        buffer.limit(bufferInfo.offset + bufferInfo.size);
        // This is where the slow motion happens: stretch the timeline of the samples.
        bufferInfo.presentationTimeUs *= slowFactor;
        muxer.writeSampleData(trackIndex, buffer, bufferInfo);
    }

    private void startMuxer(MediaFormat format) {
        if (muxerStarted) {
            return;
        }
        trackIndex = muxer.addTrack(format);
        muxer.start();
        muxerStarted = true;
    }

    private void releaseCodec() {
        if (codec == null) {
            return;
        }
        try {
            codec.stop();
        } catch (IllegalStateException exception) {
            Log.w(TAG, "Encoder already stopped", exception);
        }
        codec.release();
        codec = null;
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
    }

    private void closeMuxer() {
        if (muxer == null) {
            return;
        }
        try {
            if (muxerStarted) {
                muxer.stop();
            }
        } catch (IllegalStateException exception) {
            Log.w(TAG, "Muxer already stopped", exception);
        }
        muxer.release();
        muxer = null;
        muxerStarted = false;
    }

    /**
     * High frame rate footage needs a much higher bit rate than regular 30fps video,
     * otherwise motion turns into mush once it is played back slowly.
     */
    private static int bitRateFor(int width, int height, int slowFactor) {
        int pixels = width * height;
        int base = pixels >= 1920 * 1080 ? 20_000_000
                : pixels >= 1280 * 720 ? 12_000_000
                : 6_000_000;
        return base + (slowFactor - 1) * 2_000_000;
    }
}
