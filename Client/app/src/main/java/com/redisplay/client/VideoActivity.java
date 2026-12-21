package com.redisplay.client;

// Only the network thread updates the buckets. The UI reads the last
// qualified window, never a frame-by-frame signal that could wake the panel.
final class VideoActivity {
    private long second = -1;
    private int frames, quarters, consecutive;
    private volatile long lastMotionMs;

    long lastMotionMs() { return lastMotionMs; }

    void frame(long nowMs) {
        long current = nowMs / 1000;
        if (current != second) {
            if (current == second + 1 && frames >= 8 && Integer.bitCount(quarters) >= 3) {
                if (++consecutive >= 3) lastMotionMs = current * 1000;
            } else {
                consecutive = 0;
            }
            second = current;
            frames = quarters = 0;
        }
        frames++;
        quarters |= 1 << (int) ((nowMs % 1000) / 250);
    }
}
