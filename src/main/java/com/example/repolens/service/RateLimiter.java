package com.example.repolens.service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Service;

/**
 * Per-IP limits over a sliding one-hour window, e.g. "10 new analyses per hour".
 * Each limit has its own bucket ("analyze", "ask"), so asking questions doesn't use up analyses.
 */
@Service
public class RateLimiter {

    private static final long WINDOW_MS = 60 * 60 * 1000L;

    private final Map<String, Deque<Long>> events = new ConcurrentHashMap<>();

    /** Records one event and returns true, or returns false if the limit is reached. A limit of 0 means unlimited. */
    public boolean tryAcquire(String bucket, String ip, int perHour) {
        if (perHour <= 0) return true;
        long now = System.currentTimeMillis();
        Deque<Long> times = events.computeIfAbsent(bucket + ":" + ip, k -> new ArrayDeque<>());
        synchronized (times) {
            while (!times.isEmpty() && now - times.peekFirst() > WINDOW_MS) {
                times.pollFirst();
            }
            if (times.size() >= perHour) {
                return false;
            }
            times.addLast(now);
        }
        if (events.size() > 20_000) {
            events.entrySet().removeIf(e -> e.getValue().isEmpty());
        }
        return true;
    }

    /** Minutes until the next event is allowed again. */
    public long minutesUntilFree(String bucket, String ip) {
        Deque<Long> times = events.get(bucket + ":" + ip);
        if (times == null) return 0;
        synchronized (times) {
            Long oldest = times.peekFirst();
            if (oldest == null) return 0;
            return Math.max(1, (WINDOW_MS - (System.currentTimeMillis() - oldest) + 59_999) / 60_000);
        }
    }
}
