package com.redisplay.client;

import android.hardware.display.DisplayManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Locale;

public class NetworkServer implements Runnable {
    private static final String TAG = "ReDisplay_Net";
    private static final int MAGIC = 0x52445350; // RDSP
    private static final int VIDEO = 1;
    private static final int CONFIG = 2;
    private static final int PING = 3;
    private static final int PING_DISPLAY_ACTIVITY = 1;
    private static final int PONG = 4;
    private static final int REQUEST_IDR = 5;
    private static final int READY = 6;
    private static final int CLIENT_INFO = 7;
    private static final int CLIENT_STATS = 8;
    private static final int CLIENT_TRACE = 9;
    static final int POINTER = 10;
    private static final int INPUT_MODE = 11;
    private static final int TELEMETRY_V1 = 0x1301;
    private static final int TRACE_V1 = 0x1302;
    private static final int MAX_CONTROL_BYTES = 4096;
    private static final int MAX_VIDEO_BYTES = 4 * 1024 * 1024;
    private static final int RING_SLOTS = 6;
    private static final int INITIAL_SLOT_BYTES = 256 * 1024;

    public interface StatusListener {
        void onConnected(NetworkServer source, boolean inputEnabled);
        void onInputModeChanged(boolean enabled);
        void onDisplayActivity(NetworkServer source);
        void onDisconnected(NetworkServer source, boolean wasConnected);
        void onResolutionChanged(int width, int height, int fps);
        void onStatsUpdate(float fps, int bitrateKbps);
        boolean isDeviceLockedCached();
    }

    private final VideoDecoder decoder;
    private final StatusListener listener;
    private final DisplayManager displays;
    private volatile boolean running;
    private boolean connected; // Only read and written by the network thread.
    private final VideoActivity videoActivity;

    long lastMotionMs() { return videoActivity == null ? 0 : videoActivity.lastMotionMs(); }
    private LocalServerSocket serverSocket;
    private final String endpoint, bootstrap;
    private volatile PointerSender pointers;
    private volatile long lastPacketMs;
    PointerSender pointers() { return pointers; }
    private LocalSocket clientSocket;
    private Thread serverThread;

    public NetworkServer(VideoDecoder decoder, StatusListener listener, DisplayManager displays,
                         String endpoint, String bootstrap, boolean saverEnabled) {
        videoActivity = saverEnabled ? new VideoActivity() : null;
        this.decoder = decoder;
        this.listener = listener;
        this.displays = displays;
        this.endpoint = endpoint;
        this.bootstrap = bootstrap;
    }

    public synchronized void start() {
        if (serverThread != null || endpoint == null || !endpoint.matches("redisplay13_[0-9a-f]{32}") ||
                bootstrap == null || !bootstrap.matches("[0-9a-f]{64}")) return;
        running = true;
        serverThread = new Thread(this, "ReDisplay-NetServer");
        serverThread.start();
    }

    public synchronized void stop() {
        running = false;
        if (clientSocket != null) {
            closePeer(clientSocket);
        }
        if (serverSocket != null) {
            try { Os.shutdown(serverSocket.getFileDescriptor(), OsConstants.SHUT_RDWR); } catch (Exception ignored) {}
            try { serverSocket.close(); } catch (IOException ignored) {}
        }
        if (serverThread != null) serverThread.interrupt();
    }

    // Pre-allocated frame ring decouples socket draining from MediaCodec decode input waits.
    private static final class FrameSlot {
        byte[] data = new byte[INITIAL_SLOT_BYTES];
        int length;
        long presentationUs;
        boolean keyFrame;
        long traceId;

        void ensureCapacity(int needed) {
            if (data.length < needed) {
                int next = Math.min(MAX_VIDEO_BYTES, Math.max(needed, data.length * 2));
                data = new byte[next];
            }
        }
    }

    private static final class DecodeRing {
        private final FrameSlot[] pool = new FrameSlot[RING_SLOTS];
        private final ArrayDeque<FrameSlot> free = new ArrayDeque<>(RING_SLOTS);
        private final ArrayDeque<FrameSlot> ready = new ArrayDeque<>(RING_SLOTS);
        private boolean closed;
        private long ringDrops;
        private boolean waitingForIdr;

        DecodeRing() {
            for (int i = 0; i < RING_SLOTS; i++) {
                pool[i] = new FrameSlot();
                free.addLast(pool[i]);
            }
        }

        synchronized FrameSlot acquireForRead() {
            if (closed) return null;
            if (!free.isEmpty()) return free.removeFirst();
            // Discard the compressed backlog and resume only at a fresh reference frame.
            ringDrops += ready.size();
            while (!ready.isEmpty()) free.addLast(ready.removeFirst());
            waitingForIdr = true;
            return free.removeFirst();
        }

        synchronized boolean publish(FrameSlot slot) {
            if (closed) {
                free.addLast(slot);
                return false;
            }
            if (waitingForIdr && !slot.keyFrame) {
                ringDrops++;
                free.addLast(slot);
                return false;
            }
            waitingForIdr = false;
            ready.addLast(slot);
            notifyAll();
            return true;
        }

        synchronized FrameSlot takeNext() throws InterruptedException {
            while (!closed && ready.isEmpty()) wait();
            if (closed) return null;
            return ready.removeFirst();
        }

        synchronized void recycle(FrameSlot slot) {
            free.addLast(slot);
        }

        synchronized long takeRingDrops() {
            long drops = ringDrops;
            ringDrops = 0;
            return drops;
        }

        synchronized void close() {
            closed = true;
            while (!ready.isEmpty()) free.addLast(ready.removeFirst());
            notifyAll();
        }
    }

    // Single non-blocking uplink writer eliminates synchronized(out) contention on the NetServer loop.
    private static final class UplinkWriter implements Runnable, PointerSender.BatchSink {
        private final DataOutputStream out;
        private final Runnable onFailure;
        private final ArrayDeque<byte[]> queue = new ArrayDeque<>(64);
        private boolean closed;

        UplinkWriter(DataOutputStream out, Runnable onFailure) {
            this.out = out;
            this.onFailure = onFailure;
        }

        void sendPacket(int type, int flags, long timestampUs, byte[] payload, int length) {
            if (length > MAX_CONTROL_BYTES) return;
            byte[] packet = new byte[20 + length];
            ByteBuffer buf = ByteBuffer.wrap(packet);
            buf.putInt(MAGIC).put((byte) type).put((byte) flags).putShort((short) 0)
                    .putLong(timestampUs).putInt(length);
            if (length > 0 && payload != null) buf.put(payload, 0, length);
            synchronized (this) {
                if (closed) return;
                if (queue.size() >= 128) {
                    if (type == POINTER) return;
                    queue.pollFirst();
                }
                queue.addLast(packet);
                notifyAll();
            }
        }

        private long lastIdrRequestMs = -100;

        synchronized void requestIdr() {
            long now = SystemClock.elapsedRealtime();
            if (now - lastIdrRequestMs < 100) return;
            lastIdrRequestMs = now;
            sendControl(REQUEST_IDR, 0, null);
        }

        void sendControl(int type, long timestampUs, JSONObject json) {
            byte[] bytes = json == null ? null : json.toString().getBytes(StandardCharsets.UTF_8);
            sendPacket(type, 0, timestampUs, bytes, bytes == null ? 0 : bytes.length);
        }

        @Override
        public void enqueuePointer(long generation, byte[] payload, int length) {
            sendPacket(POINTER, 0, generation, payload, length);
        }

        synchronized void close() {
            closed = true;
            queue.clear();
            notifyAll();
        }

        @Override
        public void run() {
            try {
                while (true) {
                    byte[] packet;
                    synchronized (this) {
                        while (!closed && queue.isEmpty()) wait();
                        if (closed) return;
                        packet = queue.removeFirst();
                    }
                    out.write(packet);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                onFailure.run();
            }
        }
    }

    @Override
    public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        try {
            LocalServerSocket listenerSocket = new LocalServerSocket(endpoint);
            try {
                synchronized (this) {
                    if (!running) return;
                    serverSocket = listenerSocket;
                }
                while (running) {
                    LocalSocket socket = listenerSocket.accept();
                    try {
                        int uid = socket.getPeerCredentials().getUid();
                        if (uid != 2000 && uid != 0) continue;
                        synchronized (this) {
                            if (!running) return;
                            clientSocket = socket;
                        }
                        try { socket.setReceiveBufferSize(1024 * 1024); } catch (IOException ignored) {}
                        socket.setSoTimeout(4500);
                        lastPacketMs = SystemClock.elapsedRealtime();
                        Thread watchdog = new Thread(() -> {
                            try {
                                while (!Thread.interrupted()) {
                                    Thread.sleep(500);
                                    if (SystemClock.elapsedRealtime() - lastPacketMs > 5500) {
                                        closePeer(socket);
                                        return;
                                    }
                                }
                            } catch (InterruptedException ignored) {}
                        }, "ReDisplay-Keepalive");
                        watchdog.start();
                        connected = false;
                        try { handleClient(socket); }
                        finally {
                            watchdog.interrupt();
                            if (running) listener.onDisconnected(this, connected);
                        }
                    } catch (IOException e) {
                        if (running) Log.i(TAG, "Connection ended: " + e.getMessage());
                    } finally {
                        closePeer(socket);
                        synchronized (this) { clientSocket = null; }
                    }
                }
            } finally { listenerSocket.close(); }
        } catch (IOException e) {
            if (running) {
                Log.w(TAG, "Listener failed", e);
                listener.onDisconnected(this, false);
            }
        } finally {
            synchronized (this) { serverSocket = null; }
        }
    }

    private static void closePeer(LocalSocket socket) {
        try { socket.shutdownInput(); } catch (IOException ignored) {}
        try { socket.shutdownOutput(); } catch (IOException ignored) {}
        try { socket.close(); } catch (IOException ignored) {}
    }

    private static final class ReceivedVideo {
        private long frames;
        private long bytes;

        synchronized void add(int payloadSize) {
            frames++;
            bytes += payloadSize + 20;
        }

        synchronized long[] snapshot() {
            return new long[]{frames, bytes};
        }
    }

    private void handleClient(LocalSocket socket) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 256 * 1024));
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        SessionAuth.verify(in, out, bootstrap);
        ReceivedVideo received = new ReceivedVideo();
        DecodeRing decodeRing = new DecodeRing();
        UplinkWriter uplink = new UplinkWriter(out, () -> closePeer(socket));
        boolean configured = false;
        boolean trace = false;
        long lastPresentationUs = 0;
        Thread reporter = null;
        Thread inputWriter = null;
        Thread uplinkThread = null;
        Thread decodeThread = null;
        byte[] headerBuf = new byte[20];
        ByteBuffer headerView = ByteBuffer.wrap(headerBuf);

        try {
            while (running) {
                in.readFully(headerBuf, 0, 20);
                headerView.position(0);
                if (headerView.getInt() != MAGIC) throw new IOException("Invalid packet magic");
                int type = headerView.get() & 0xff;
                int flags = headerView.get() & 0xff;
                int reserved = headerView.getShort() & 0xffff;
                long timestampUs = headerView.getLong();
                int size = headerView.getInt();

                if (type == CONFIG && size == 12 && !configured) {
                    int w = in.readInt();
                    int h = in.readInt();
                    int fps = in.readInt();
                    if (w <= 0 || w > 8192 || h <= 0 || h > 8192 || fps <= 0 || fps > 240) {
                        throw new IOException("Invalid stream dimensions or refresh rate");
                    }
                    configured = true;
                    Log.i(TAG, "Config received: " + w + "x" + h + " @" + fps + "Hz");
                    listener.onResolutionChanged(w, h, fps);
                    decoder.reconfigure(w, h, fps);
                    try {
                        if (!decoder.waitUntilReady()) throw new IOException("Decoder did not become ready");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted while waiting for decoder", e);
                    }
                    if ((flags & ~1) != 0 || (reserved != TRACE_V1 && reserved != TELEMETRY_V1)) {
                        throw new IOException("Unsupported session configuration");
                    }
                    try { socket.setSoTimeout(0); } catch (IOException ignored) {}

                    uplinkThread = new Thread(uplink, "ReDisplay-Uplink");
                    uplinkThread.start();
                    uplink.sendControl(READY, 0, null);

                    decodeThread = new Thread(() -> {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
                        try {
                            while (running) {
                                FrameSlot slot = decodeRing.takeNext();
                                if (slot == null) break;
                                boolean ok = decoder.decode(slot.data, slot.length, slot.presentationUs, slot.keyFrame, slot.traceId);
                                decodeRing.recycle(slot);
                                if (!ok) uplink.requestIdr();
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }, "ReDisplay-DecodeInput");
                    decodeThread.start();

                    boolean inputEnabled = (flags & 1) != 0;
                    pointers = new PointerSender(uplink, inputEnabled);
                    inputWriter = new Thread(pointers, "ReDisplay-Pointer");
                    inputWriter.start();
                    connected = true;
                    listener.onConnected(this, inputEnabled);
                    trace = reserved == TRACE_V1;
                    final int telemetry = reserved;
                    reporter = new Thread(() -> report(uplink, received, decodeRing, telemetry), "ReDisplay-Telemetry");
                    reporter.start();
                } else if (type == VIDEO && configured && size > 0 && size <= MAX_VIDEO_BYTES) {
                    FrameSlot slot = decodeRing.acquireForRead();
                    if (slot == null) throw new IOException("Decode ring closed");
                    slot.ensureCapacity(size);
                    in.readFully(slot.data, 0, size);
                    received.add(size);
                    if (videoActivity != null) videoActivity.frame(SystemClock.elapsedRealtime());
                    long presentationUs = Math.max(lastPresentationUs + 1, System.nanoTime() / 1000);
                    lastPresentationUs = presentationUs;
                    slot.length = size;
                    slot.presentationUs = presentationUs;
                    slot.keyFrame = (flags & 1) != 0;
                    slot.traceId = trace ? timestampUs : 0;
                    if (!decodeRing.publish(slot)) uplink.requestIdr();
                } else if (configured && type == INPUT_MODE && size == 0 && flags <= 1 && timestampUs > 0) {
                    PointerSender sender = pointers;
                    if (sender != null) sender.setMode(flags == 1, timestampUs);
                    uplink.sendPacket(INPUT_MODE, flags, timestampUs, null, 0);
                    listener.onInputModeChanged(flags == 1);
                } else if (configured && type == PING && size == 0) {
                    if (videoActivity != null && (flags & PING_DISPLAY_ACTIVITY) != 0) {
                        listener.onDisplayActivity(this);
                    }
                    if (trace) {
                        long receiveUs = System.nanoTime() / 1000;
                        byte[] times = ByteBuffer.allocate(16).putLong(receiveUs)
                                .putLong(System.nanoTime() / 1000).array();
                        uplink.sendPacket(PONG, 0, timestampUs, times, times.length);
                    } else {
                        uplink.sendControl(PONG, timestampUs, null);
                    }
                } else {
                    throw new IOException("Invalid packet type/size: " + type + "/" + size);
                }
                lastPacketMs = SystemClock.elapsedRealtime();
            }
        } finally {
            PointerSender sender = pointers;
            pointers = null;
            if (sender != null) sender.close();
            decodeRing.close();
            uplink.close();
            closePeer(socket);
            if (decodeThread != null) {
                decodeThread.interrupt();
                try { decodeThread.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            if (inputWriter != null) {
                inputWriter.interrupt();
                try { inputWriter.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            if (uplinkThread != null) {
                uplinkThread.interrupt();
                try { uplinkThread.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            if (configured) {
                decoder.endStream();
            }
            if (reporter != null) {
                reporter.interrupt();
                try { reporter.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private void report(UplinkWriter uplink, ReceivedVideo received, DecodeRing decodeRing, int telemetryVersion) {
        boolean trace = telemetryVersion == TRACE_V1;
        boolean telemetry = trace || telemetryVersion == TELEMETRY_V1;
        long lastTime = SystemClock.elapsedRealtime();
        long lastReceived = 0, lastBytes = 0, lastDecoded = 0, lastSubmitted = 0;
        long cumulativeRingDrops = 0;
        try {
            if (telemetry) uplink.sendControl(CLIENT_INFO, 0, describeDevice());
            while (running && !Thread.currentThread().isInterrupted()) {
                Thread.sleep(1000);
                long now = SystemClock.elapsedRealtime();
                long windowMs = now - lastTime;
                double seconds = windowMs / 1000.0;
                long[] tcp = received.snapshot();
                VideoDecoder.Stats decoderStats = decoder.takeStats();
                cumulativeRingDrops += decodeRing.takeRingDrops();
                double rxFps = (tcp[0] - lastReceived) / seconds;
                double decodedFps = (decoderStats.decoded - lastDecoded) / seconds;
                double submittedFps = (decoderStats.submitted - lastSubmitted) / seconds;
                double mbps = (tcp[1] - lastBytes) * 8.0 / windowMs / 1000.0;
                JSONObject decode = timing(decoderStats.decodeUs);
                JSONObject surface = timing(decoderStats.surfaceGapsUs);
                Log.i(TAG, String.format(Locale.US,
                        "[Android] TCP %.1f FPS | Decoder %.1f FPS | %.1f Mbps | Decode drops %d | Decode P95 %.2f ms | Surface submit gap P95 %.2f ms",
                        rxFps, decodedFps, mbps, decoderStats.inputDrops + cumulativeRingDrops,
                        decode.optDouble("p95Ms", 0), surface.optDouble("p95Ms", 0)));
                listener.onStatsUpdate((float) decodedFps, (int) (mbps * 1000));

                if (telemetry) {
                    JSONObject stats = new JSONObject()
                            .put("windowMs", windowMs).put("receivedFrames", tcp[0]).put("receivedBytes", tcp[1])
                            .put("receivedFps", rxFps).put("decodedFps", decodedFps).put("surfaceFps", submittedFps)
                            .put("decodedFrames", decoderStats.decoded).put("surfaceFrames", decoderStats.submitted)
                            .put("inputDrops", decoderStats.inputDrops + cumulativeRingDrops)
                            .put("abandonedFrames", decoderStats.abandoned)
                            .put("pendingFrames", decoderStats.pending).put("pendingPeak", decoderStats.pendingPeak)
                            .put("decode", decode).put("surfaceGap", surface)
                            .put("inputWait", timing(decoderStats.inputWait))
                            .put("codecResidence", timing(decoderStats.residence))
                            .put("deviceLocked", listener.isDeviceLockedCached());
                    Display.Mode mode = displayMode();
                    if (mode != null) {
                        stats.put("displayHz", mode.getRefreshRate());
                    }
                    uplink.sendControl(CLIENT_STATS, 0, stats);
                    if (trace) sendTrace(uplink, decoder.takeTrace());
                }
                lastTime = now;
                lastReceived = tcp[0];
                lastBytes = tcp[1];
                lastDecoded = decoderStats.decoded;
                lastSubmitted = decoderStats.submitted;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (JSONException e) {
            Log.w(TAG, "Telemetry data unavailable", e);
        }
    }

    private Display.Mode displayMode() {
        Display display = displays == null ? null : displays.getDisplay(Display.DEFAULT_DISPLAY);
        return display == null ? null : display.getMode();
    }

    private JSONObject describeDevice() throws JSONException {
        JSONObject result = decoder.describeCodec()
                .put("model", Build.MODEL).put("androidVersion", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) result.put("soc", Build.SOC_MODEL);
        Display display = displays == null ? null : displays.getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) {
            Display.Mode current = display.getMode();
            result.put("panelWidth", current.getPhysicalWidth()).put("panelHeight", current.getPhysicalHeight());
            JSONArray modes = new JSONArray();
            for (Display.Mode mode : display.getSupportedModes()) {
                modes.put(new JSONObject().put("width", mode.getPhysicalWidth()).put("height", mode.getPhysicalHeight())
                        .put("hz", mode.getRefreshRate()));
                if (modes.length() >= 32) break;
            }
            result.put("displayModes", modes);
        }
        return result;
    }

    private static JSONObject timing(long[] samples) throws JSONException {
        if (samples.length == 0) return new JSONObject().put("samples", 0);
        Arrays.sort(samples);
        long totalUs = 0;
        for (long us : samples) totalUs += us;
        return new JSONObject().put("samples", samples.length)
                .put("avgMs", totalUs / (1000.0 * samples.length))
                .put("p50Ms", samples[(samples.length * 50 - 1) / 100] / 1000.0)
                .put("p95Ms", samples[(samples.length * 95 - 1) / 100] / 1000.0)
                .put("p99Ms", samples[(samples.length * 99 - 1) / 100] / 1000.0);
    }

    private static void sendTrace(UplinkWriter uplink, long[][] samples) {
        if (samples.length == 0) return;
        final int maxPerPacket = MAX_CONTROL_BYTES / 32;
        for (int offset = 0; offset < samples.length; offset += maxPerPacket) {
            int count = Math.min(maxPerPacket, samples.length - offset);
            ByteBuffer payload = ByteBuffer.allocate(count * 32);
            for (int i = 0; i < count; i++) {
                long[] sample = samples[offset + i];
                payload.putLong(sample[0]).putLong(sample[1]).putLong(sample[2]).putLong(sample[3]);
            }
            byte[] bytes = payload.array();
            uplink.sendPacket(CLIENT_TRACE, 0, 0, bytes, bytes.length);
        }
    }
}
