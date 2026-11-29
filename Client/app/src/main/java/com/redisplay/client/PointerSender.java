package com.redisplay.client;

import android.view.MotionEvent;
import java.util.Arrays;

// Zero-allocation ring buffer producer with batch coalescing for high-rate touch/stylus input.
final class PointerSender implements Runnable {
    interface BatchSink {
        void enqueuePointer(long generation, byte[] payload, int length);
    }

    private static final int RECORD_SIZE = 10;
    private static final int CAPACITY = 128;
    private static final int MAX_BATCH_RECORDS = 32;

    private final BatchSink sink;
    private final byte[] ring = new byte[CAPACITY * RECORD_SIZE];
    private final byte[] drainBuf = new byte[MAX_BATCH_RECORDS * RECORD_SIZE];
    private int head;
    private int count;
    private final boolean[] active = new boolean[32];
    private boolean closed;
    private boolean skipGesture;
    private boolean enabled;
    private long generation;

    PointerSender(BatchSink sink, boolean enabled) {
        this.sink = sink;
        this.enabled = enabled;
    }

    synchronized boolean isEnabled() {
        return enabled && !closed;
    }

    synchronized void setMode(boolean enabled, long generation) {
        this.enabled = enabled;
        this.generation = generation;
        head = 0;
        count = 0;
        Arrays.fill(active, false);
        skipGesture = true;
    }

    synchronized void close() {
        closed = true;
        head = 0;
        count = 0;
        notifyAll();
    }

    synchronized void cancel() {
        head = 0;
        count = 0;
        if (isEnabled()) {
            pushRecordLocked(5, 0, 0, 0, 0, 0);
        }
        Arrays.fill(active, false);
        skipGesture = true;
        notifyAll();
    }

    private static int axis(float value, int maximum) {
        return Math.round(Math.max(0f, Math.min(1f, value)) * maximum);
    }

    private void pushRecordLocked(int phase, int tool, int id, int nx, int ny, int p) {
        if (count > 0 && phase == 2 && tool == 1) {
            int lastIdx = (head + count - 1) % CAPACITY;
            int off = lastIdx * RECORD_SIZE;
            if (ring[off] == 2 && ring[off + 1] == 1 && (ring[off + 2] & 0xff) == id) {
                ring[off + 4] = (byte) (nx >> 8);
                ring[off + 5] = (byte) nx;
                ring[off + 6] = (byte) (ny >> 8);
                ring[off + 7] = (byte) ny;
                ring[off + 8] = (byte) (p >> 8);
                ring[off + 9] = (byte) p;
                return;
            }
        }
        if (count >= CAPACITY) {
            cancel();
            return;
        }
        int slot = (head + count) % CAPACITY;
        int off = slot * RECORD_SIZE;
        ring[off] = (byte) phase;
        ring[off + 1] = (byte) tool;
        ring[off + 2] = (byte) id;
        ring[off + 3] = 0;
        ring[off + 4] = (byte) (nx >> 8);
        ring[off + 5] = (byte) nx;
        ring[off + 6] = (byte) (ny >> 8);
        ring[off + 7] = (byte) ny;
        ring[off + 8] = (byte) (p >> 8);
        ring[off + 9] = (byte) p;
        count++;
    }

    private void sample(MotionEvent e, int i, int history, int phase, int width, int height) {
        if (skipGesture) return;
        int id = e.getPointerId(i);
        int type = e.getToolType(i);
        int tool = type == MotionEvent.TOOL_TYPE_FINGER ? 1 : type == MotionEvent.TOOL_TYPE_STYLUS ? 2 :
                   type == MotionEvent.TOOL_TYPE_ERASER ? 3 : 0;
        if (tool == 0 || id < 0 || id >= active.length) return;
        float x = history < 0 ? e.getX(i) : e.getHistoricalX(i, history);
        float y = history < 0 ? e.getY(i) : e.getHistoricalY(i, history);
        float pressure = history < 0 ? e.getPressure(i) : e.getHistoricalPressure(i, history);
        if (phase == 1) {
            if (x < 0 || x >= width || y < 0 || y >= height) return;
            active[id] = true;
        } else if (!active[id]) return;
        if (phase >= 3) active[id] = false;
        int nx = axis(x / Math.max(1, width - 1), 65535);
        int ny = axis(y / Math.max(1, height - 1), 65535);
        int p = axis(pressure, 1024);
        pushRecordLocked(phase, tool, id, nx, ny, p);
    }

    synchronized void motion(MotionEvent e, int width, int height) {
        if (!isEnabled() || width < 1 || height < 1) return;
        int action = e.getActionMasked(), index = e.getActionIndex();
        if (action == MotionEvent.ACTION_CANCEL || e.getPointerCount() > 10) {
            cancel();
            return;
        }
        if (action == MotionEvent.ACTION_DOWN) skipGesture = false;
        if (skipGesture) return;
        if (action == MotionEvent.ACTION_MOVE) {
            for (int h = 0; h < e.getHistorySize(); h++)
                for (int i = 0; i < e.getPointerCount(); i++)
                    if (e.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) sample(e, i, h, 2, width, height);
            for (int i = 0; i < e.getPointerCount(); i++) sample(e, i, -1, 2, width, height);
        } else if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            sample(e, index, -1, 1, width, height);
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
            sample(e, index, -1, (e.getFlags() & MotionEvent.FLAG_CANCELED) != 0 ? 4 : 3, width, height);
        }
        if (count > 0) notifyAll();
    }

    @Override
    public void run() {
        try {
            while (true) {
                int batchCount;
                long mode;
                synchronized (this) {
                    while (!closed && count == 0) wait();
                    if (closed) return;
                    batchCount = Math.min(count, MAX_BATCH_RECORDS);
                    mode = generation;
                    for (int i = 0; i < batchCount; i++) {
                        int slot = (head + i) % CAPACITY;
                        System.arraycopy(ring, slot * RECORD_SIZE, drainBuf, i * RECORD_SIZE, RECORD_SIZE);
                    }
                    head = (head + batchCount) % CAPACITY;
                    count -= batchCount;
                }
                sink.enqueuePointer(mode, drainBuf, batchCount * RECORD_SIZE);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
