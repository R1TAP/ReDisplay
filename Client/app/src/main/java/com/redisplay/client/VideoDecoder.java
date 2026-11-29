package com.redisplay.client;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.util.LongSparseArray;
import android.util.Range;
import android.view.Surface;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;

public class VideoDecoder {
    private static final String TAG = "ReDisplay_Decoder";
    private static final String MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_AVC;

    private final HandlerThread callbackThread = new HandlerThread("ReDisplay-MediaCodec", Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler callbackHandler;

    // Fine-grained locks: inputLock guards inputBuffers availability; stateLock guards lifecycle/stats.
    // ByteBuffer copy, queueInputBuffer, and releaseOutputBuffer execute OUTSIDE both locks.
    private final Object inputLock = new Object();
    private final Object stateLock = new Object();
    private final ArrayDeque<Integer> inputBuffers = new ArrayDeque<>();

    private volatile MediaCodec codec;
    private volatile int codecGeneration;
    private volatile Surface surface;
    private volatile float panelHz;
    private volatile long expectedPresentationNs;
    private volatile long sfLeadNs = 2_000_000L;

    private int width;
    private int height;
    private int fps;
    private boolean hasConfig;
    private boolean released;
    private boolean needsIdr = true;
    private boolean flushAtIdr;
    private boolean lowLatency;

    private long decodedFrames;
    private long submittedFrames;
    private long droppedFrames;
    private long abandonedFrames;
    private int pendingFrames;
    private int pendingPeak;

    private final long[] decodeTimesUs = new long[512];
    private final long[] surfaceGapsUs = new long[512];
    private final long[] inputWaitUs = new long[512];
    private final long[] residenceUs = new long[512];
    // H.264 is configured without B frames. Pair by PTS and discard entries skipped by codec.
    private final long[] queuedPts = new long[512];
    private final long[] queuedTime = new long[512];
    private int queueHead, queueLength, waitSamples, residenceSamples;
    private int decodeSamples;
    private int surfaceSamples;
    private long lastSurfaceUs;
    private long lastRequestedVsyncNs;
    private final LongSparseArray<Long> traceIds = new LongSparseArray<>();
    private final ArrayDeque<long[]> traceOutput = new ArrayDeque<>();

    public VideoDecoder() {
        callbackThread.start();
        callbackHandler = new Handler(callbackThread.getLooper());
    }

    public void setPanelRefreshRate(float hz) {
        if (Math.abs(panelHz - hz) > 0.5f) {
            synchronized (stateLock) {
                lastRequestedVsyncNs = 0;
            }
        }
        panelHz = hz;
    }

    // Receives real Choreographer FrameTimeline expectedPresentation and app/SF latch deadline.
    // On SM8550 120 Hz, expectedPresentation - deadline = sf.workDuration (~8.23 ms).
    public void setDisplayTimeline(long expectedPresentationTimeNs, long deadlineTimeNs) {
        expectedPresentationNs = expectedPresentationTimeNs;
        if (expectedPresentationTimeNs > 0 && deadlineTimeNs > 0 && expectedPresentationTimeNs > deadlineTimeNs) {
            final float hz = panelHz;
            final long period = hz > 0 ? Math.round(1_000_000_000.0 / hz) : 16_666_667L;
            final long maxLead = Math.max(period, 12_000_000L);
            long offset = expectedPresentationTimeNs - deadlineTimeNs;
            if (offset >= 2_000_000L && offset <= maxLead) {
                sfLeadNs = offset;
            }
        }
    }

    // Monotonic future VSync scheduler:
    // - Anchors earliest reachable VSync using real SF latch lead time (sfLeadNs), preventing
    //   stale-VSync labeling that causes two frames to collide at the next SF latch.
    // - Never falls back to immediate release(true) / timestamp 0 when VSync-locked, eliminating
    //   BLASTBufferQueue timestamp inversions and dropped frames.
    // - Returns -1 only when display refresh does not match stream fps or timeline is unavailable.
    private long computeRenderTimestampNs(long now) {
        final float hz = panelHz;
        final int targetFps = fps;
        if (hz <= 0 || targetFps <= 0 || Math.abs(hz - targetFps) > 0.5f) return -1L;
        final long anchor = expectedPresentationNs;
        if (anchor <= 0 || Math.abs(now - anchor) > 250_000_000L) return -1L;
        final long period = Math.round(1_000_000_000.0 / hz);
        final long lead = Math.min(Math.max(sfLeadNs, 2_000_000L), period);
        final long earliest = now + lead;
        final long firstVsync = anchor + Math.floorDiv(earliest - anchor + period - 1, period) * period;
        long vsync = Math.max(firstVsync, lastRequestedVsyncNs + period);
        // Bound queue depth to <= 2 refresh periods beyond the earliest reachable VSync without
        // inverting timestamps back to `now`.
        if (vsync - firstVsync > 2 * period) {
            vsync = firstVsync;
        }
        lastRequestedVsyncNs = vsync;
        return vsync - 750_000L;
    }

    public void setSurface(Surface newSurface) {
        synchronized (stateLock) {
            surface = newSurface;
            MediaCodec current = codec;
            if (current != null && newSurface != null && newSurface.isValid()) {
                try {
                    current.setOutputSurface(newSurface);
                    return;
                } catch (RuntimeException e) {
                    Log.w(TAG, "Output surface changed, recreating decoder", e);
                }
            }
            closeCodecLocked();
            openCodecLocked();
        }
    }

    public void reconfigure(int newWidth, int newHeight, int newFps) {
        synchronized (stateLock) {
            closeCodecLocked();
            width = newWidth;
            height = newHeight;
            fps = newFps;
            hasConfig = true;
            decodedFrames = 0;
            submittedFrames = 0;
            abandonedFrames = 0;
            pendingPeak = 0;
            droppedFrames = 0;
            decodeSamples = 0;
            surfaceSamples = 0;
            lastSurfaceUs = 0;
            traceOutput.clear();
            waitSamples = 0;
            residenceSamples = 0;
            openCodecLocked();
        }
    }

    public boolean waitUntilReady() throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + 1800;
        synchronized (inputLock) {
            while (!released && hasConfig && inputBuffers.isEmpty()) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) break;
                inputLock.wait(remaining);
            }
            return !inputBuffers.isEmpty();
        }
    }

    public void endStream() {
        synchronized (stateLock) {
            hasConfig = false;
            closeCodecLocked();
        }
    }

    private void openCodecLocked() {
        Surface targetSurface = surface;
        if (released || !hasConfig || targetSurface == null || !targetSurface.isValid()) return;
        MediaCodec created = null;
        try {
            // Use the platform's primary full-speed hardware decoder (e.g. c2.qti.avc.decoder on SM8550,
            // which provides 2x blocks-per-second and 220 Mbps headroom vs the throttled .low_latency alias).
            created = MediaCodec.createDecoderByType(MIME_TYPE);
            final int gen = ++codecGeneration;
            final MediaCodec.Callback callback = new MediaCodec.Callback() {
                @Override
                public void onInputBufferAvailable(MediaCodec source, int index) {
                    if (codecGeneration != gen || codec != source) return;
                    synchronized (inputLock) {
                        if (codecGeneration != gen || codec != source) return;
                        inputBuffers.addLast(index);
                        inputLock.notifyAll();
                    }
                }

                @Override
                public void onOutputBufferAvailable(MediaCodec source, int index, MediaCodec.BufferInfo info) {
                    if (codecGeneration != gen || codec != source) return;
                    final boolean picture = info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
                    final long outputUs = System.nanoTime() / 1000;
                    final Surface activeSurface = surface;
                    final boolean render = picture && activeSurface != null && activeSurface.isValid();
                    long renderTs = -1L;
                    if (picture) {
                        synchronized (stateLock) {
                            if (codecGeneration != gen || codec != source) return;
                            decodedFrames++;
                            if (pendingFrames > 0) pendingFrames--;
                            while (queueLength > 0 && queuedPts[queueHead] <= info.presentationTimeUs) {
                                if (queuedPts[queueHead] == info.presentationTimeUs) {
                                    residenceUs[residenceSamples++ % residenceUs.length] = outputUs - queuedTime[queueHead];
                                }
                                queueHead = (queueHead + 1) % queuedPts.length;
                                queueLength--;
                            }
                            long duration = outputUs - info.presentationTimeUs;
                            if (duration >= 0) decodeTimesUs[decodeSamples++ % decodeTimesUs.length] = duration;
                            if (render) renderTs = computeRenderTimestampNs(System.nanoTime());
                        }
                    }

                    // Release to SurfaceFlinger OUTSIDE stateLock/inputLock so input feeding never blocks.
                    long submittedUs = 0;
                    try {
                        if (render) {
                            if (renderTs > 0) {
                                source.releaseOutputBuffer(index, renderTs);
                            } else {
                                source.releaseOutputBuffer(index, true);
                            }
                            submittedUs = System.nanoTime() / 1000;
                        } else {
                            source.releaseOutputBuffer(index, false);
                        }
                    } catch (RuntimeException e) {
                        Log.w(TAG, "Output buffer failed", e);
                        synchronized (stateLock) {
                            if (codecGeneration == gen && codec == source) closeCodecLocked();
                        }
                        return;
                    }

                    if (render || (picture && traceIds.size() > 0)) {
                        synchronized (stateLock) {
                            if (codecGeneration != gen || codec != source) return;
                            if (render) {
                                if (lastSurfaceUs != 0) {
                                    surfaceGapsUs[surfaceSamples++ % surfaceGapsUs.length] = submittedUs - lastSurfaceUs;
                                }
                                lastSurfaceUs = submittedUs;
                                submittedFrames++;
                            }
                            if (picture && traceIds.size() > 0) {
                                Long id = traceIds.get(info.presentationTimeUs);
                                if (id != null) {
                                    traceIds.delete(info.presentationTimeUs);
                                    if (traceOutput.size() < 512) {
                                        traceOutput.addLast(new long[]{id, info.presentationTimeUs, outputUs, submittedUs});
                                    }
                                }
                            }
                        }
                    }
                }

                @Override
                public void onError(MediaCodec source, MediaCodec.CodecException error) {
                    synchronized (stateLock) {
                        if (codecGeneration != gen || codec != source) return;
                        Log.e(TAG, "Decoder error", error);
                        closeCodecLocked();
                    }
                }

                @Override
                public void onOutputFormatChanged(MediaCodec source, MediaFormat format) {
                    Log.i(TAG, "Output format: " + format);
                }
            };
            created.setCallback(callback, callbackHandler);

            MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, width, height);
            lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && created.getCodecInfo()
                    .getCapabilitiesForType(MIME_TYPE)
                    .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency);
            if (lowLatency) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            format.setInteger(MediaFormat.KEY_PRIORITY, 0);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            // Keep VPU DVFS at peak OPP clock for minimum per-frame hardware decode residence.
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, Math.max(fps * 10, 1200));

            created.configure(format, targetSurface, null, 0);
            codec = created;
            created.start();
            Log.i(TAG, "Decoder: " + created.getName() + " " + width + "x" + height + " @" + fps + " lowLatency=" + lowLatency);
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Could not start decoder", e);
            if (created != null && created != codec) {
                try { created.release(); } catch (RuntimeException ignored) {}
            }
            closeCodecLocked();
        }
    }

    // Returns false when the receiver needs a fresh IDR. Runs on dedicated ReDisplay-DecodeInput thread.
    public boolean decode(byte[] data, int length, long timestampUs, boolean keyFrame, long traceId) {
        MediaCodec target;
        int gen;
        synchronized (stateLock) {
            if (released || !hasConfig || surface == null || !surface.isValid()) {
                droppedFrames++;
                return true;
            }
            if (codec == null && keyFrame) openCodecLocked();
            if (codec == null || (needsIdr && !keyFrame)) {
                droppedFrames++;
                return false;
            }
            if (flushAtIdr) {
                // Fast flush (1-3 ms) instead of 50-150 ms codec teardown/recreate.
                try {
                    codec.flush();
                    synchronized (inputLock) {
                        inputBuffers.clear();
                    }
                    abandonedFrames += pendingFrames;
                    pendingFrames = 0;
                    queueLength = 0;
                    queueHead = 0;
                    lastRequestedVsyncNs = 0;
                    traceIds.clear();
                    flushAtIdr = false;
                    codec.start();
                } catch (RuntimeException e) {
                    Log.w(TAG, "Fast codec flush failed, recreating decoder", e);
                    closeCodecLocked();
                    openCodecLocked();
                    if (codec == null) {
                        droppedFrames++;
                        return false;
                    }
                }
            }
            target = codec;
            gen = codecGeneration;
        }

        Integer index = null;
        long waitUs = 0;
        try {
            final long waitStart = System.nanoTime();
            final long deadline = SystemClock.elapsedRealtime() + 12;
            synchronized (inputLock) {
                while (codecGeneration == gen && codec == target && inputBuffers.isEmpty()) {
                    long remaining = deadline - SystemClock.elapsedRealtime();
                    if (remaining <= 0) break;
                    inputLock.wait(remaining);
                }
                if (codecGeneration == gen && codec == target) {
                    index = inputBuffers.pollFirst();
                }
            }
            waitUs = (System.nanoTime() - waitStart) / 1000;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            synchronized (stateLock) {
                needsIdr = true;
                droppedFrames++;
            }
            return false;
        }

        if (index == null) {
            synchronized (stateLock) {
                inputWaitUs[waitSamples++ % inputWaitUs.length] = waitUs;
                if (codecGeneration == gen && codec == target) flushAtIdr = true;
                needsIdr = true;
                droppedFrames++;
            }
            return false;
        }

        // Copy compressed access unit and queue into MediaCodec OUTSIDE locks.
        try {
            ByteBuffer input = target.getInputBuffer(index);
            if (input == null || input.capacity() < length) {
                Log.w(TAG, "Access unit exceeded codec input capacity: " + length);
                synchronized (stateLock) {
                    if (codecGeneration == gen && codec == target) closeCodecLocked();
                    needsIdr = true;
                    droppedFrames++;
                }
                return false;
            }
            input.clear();
            input.put(data, 0, length);
            long queuedUs = System.nanoTime() / 1000;
            synchronized (stateLock) {
                if (codecGeneration != gen || codec != target) {
                    droppedFrames++;
                    return false;
                }
                inputWaitUs[waitSamples++ % inputWaitUs.length] = waitUs;
                if (queueLength == queuedPts.length) {
                    queueHead = (queueHead + 1) % queuedPts.length;
                    queueLength--;
                }
                int slot = (queueHead + queueLength++) % queuedPts.length;
                queuedTime[slot] = queuedUs;
                queuedPts[slot] = timestampUs;
                if (traceId > 0 && traceIds.size() < 512) traceIds.put(timestampUs, traceId);
                pendingPeak = Math.max(pendingPeak, ++pendingFrames);
                needsIdr = false;
            }
            target.queueInputBuffer(index, 0, length, timestampUs, 0);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Input buffer failed", e);
            synchronized (stateLock) {
                if (codecGeneration == gen && codec == target) closeCodecLocked();
                needsIdr = true;
                droppedFrames++;
            }
            return false;
        }
    }

    static final class Stats {
        final long decoded, submitted, inputDrops, abandoned;
        final int pending, pendingPeak;
        final long[] decodeUs, surfaceGapsUs, inputWait, residence;

        Stats(long decoded, long submitted, long inputDrops, long abandoned, int pending,
              int pendingPeak, long[] decodeUs, long[] surfaceGapsUs, long[] inputWait, long[] residence) {
            this.decoded = decoded;
            this.submitted = submitted;
            this.inputDrops = inputDrops;
            this.abandoned = abandoned;
            this.pending = pending;
            this.pendingPeak = pendingPeak;
            this.decodeUs = decodeUs;
            this.inputWait = inputWait;
            this.residence = residence;
            this.surfaceGapsUs = surfaceGapsUs;
        }
    }

    Stats takeStats() {
        synchronized (stateLock) {
            Stats stats = new Stats(decodedFrames, submittedFrames, droppedFrames, abandonedFrames,
                    pendingFrames, pendingPeak, Arrays.copyOf(decodeTimesUs, Math.min(decodeSamples, decodeTimesUs.length)),
                    Arrays.copyOf(surfaceGapsUs, Math.min(surfaceSamples, surfaceGapsUs.length)),
                    Arrays.copyOf(inputWaitUs, Math.min(waitSamples, inputWaitUs.length)),
                    Arrays.copyOf(residenceUs, Math.min(residenceSamples, residenceUs.length)));
            waitSamples = 0;
            residenceSamples = 0;
            decodeSamples = 0;
            surfaceSamples = 0;
            pendingPeak = pendingFrames;
            return stats;
        }
    }

    long[][] takeTrace() {
        synchronized (stateLock) {
            long[][] samples = traceOutput.toArray(new long[0][]);
            traceOutput.clear();
            return samples;
        }
    }

    JSONObject describeCodec() throws JSONException {
        synchronized (stateLock) {
            JSONObject result = new JSONObject();
            if (codec == null) return result;
            result.put("decoder", codec.getName()).put("lowLatencyEnabled", lowLatency);
            try {
                MediaCodecInfo info = codec.getCodecInfo();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    result.put("hardwareAccelerated", info.isHardwareAccelerated());
                }
                MediaCodecInfo.VideoCapabilities video = info.getCapabilitiesForType(MIME_TYPE).getVideoCapabilities();
                if (video != null && video.isSizeSupported(width, height)) {
                    result.put("advertisedMaxFps", video.getSupportedFrameRatesFor(width, height).getUpper());
                    result.put("requestedRateSupported", video.areSizeAndRateSupported(width, height, fps));
                    Range<Double> measured = video.getAchievableFrameRatesFor(width, height);
                    if (measured != null) result.put("estimatedMaxFps", measured.getUpper());
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Decoder capability query unavailable", e);
            }
            return result;
        }
    }

    private void closeCodecLocked() {
        MediaCodec old = codec;
        codec = null;
        codecGeneration++;
        abandonedFrames += pendingFrames;
        pendingFrames = 0;
        lastRequestedVsyncNs = 0;
        lastSurfaceUs = 0;
        queueLength = 0;
        queueHead = 0;
        traceIds.clear();
        needsIdr = true;
        flushAtIdr = false;
        synchronized (inputLock) {
            inputBuffers.clear();
            inputLock.notifyAll();
        }
        if (old == null) return;
        try { old.release(); } catch (RuntimeException e) { Log.w(TAG, "Decoder release failed", e); }
    }

    public void release() {
        synchronized (stateLock) {
            released = true;
            closeCodecLocked();
        }
        callbackThread.quitSafely();
    }
}
