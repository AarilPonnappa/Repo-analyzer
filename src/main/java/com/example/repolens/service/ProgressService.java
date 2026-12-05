package com.example.repolens.service;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.example.repolens.dto.AnalysisViews.ProgressEvent;

/**
 * Live progress for running analyses, sent to the browser with Server-Sent Events.
 * The pipeline publishes each stage; every open result page for that run receives it.
 */
@Service
public class ProgressService {

    private static final long TIMEOUT_MS = 15 * 60 * 1000L;   // the browser reconnects automatically after this

    private final Map<Long, List<SseEmitter>> emitters = new ConcurrentHashMap<>();

    /** Opens a stream for one run and immediately sends its current state. */
    public SseEmitter subscribe(long runId, ProgressEvent current) {
        SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        if (!send(emitter, current)) {
            return emitter;
        }
        if (current.finished()) {
            emitter.complete();
            return emitter;
        }
        List<SseEmitter> list = emitters.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable remove = () -> list.remove(emitter);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(e -> remove.run());
        return emitter;
    }

    public void publish(ProgressEvent event) {
        List<SseEmitter> list = emitters.get(event.id());
        if (list == null) return;
        for (SseEmitter emitter : list) {
            if (!send(emitter, event)) {
                list.remove(emitter);
            } else if (event.finished()) {
                emitter.complete();
            }
        }
        if (event.finished()) {
            emitters.remove(event.id());
        }
    }

    private static boolean send(SseEmitter emitter, ProgressEvent event) {
        try {
            emitter.send(SseEmitter.event().name("status").data(event));
            return true;
        } catch (IOException | IllegalStateException e) {
            emitter.completeWithError(e);
            return false;
        }
    }
}
