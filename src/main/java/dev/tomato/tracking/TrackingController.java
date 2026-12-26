package dev.tomato.tracking;

import dev.tomato.auth.Actor;
import dev.tomato.common.ApiException;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@RestController
@RequestMapping("/api/orders")
public class TrackingController {
    private record Client(SseEmitter emitter, long admitted, java.util.concurrent.atomic.AtomicReference<TrackingService.Snapshot> last) {}
    private final TrackingService service;
    private final ConcurrentMap<UUID, Set<Client>> subscriptions = new ConcurrentHashMap<>();
    private final AtomicInteger clientCount = new AtomicInteger();
    private static final long STREAM_TIMEOUT_MS=30*60*1000L;
    private static final int MAX_CLIENTS=500;
    private volatile long lastHeartbeat=System.currentTimeMillis();

    public TrackingController(TrackingService service) { this.service=service; }

    @GetMapping(value="/{id}/track", produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter track(@PathVariable UUID id) {
        var initial=service.authorized(id,Actor.current());
        if(clientCount.incrementAndGet()>MAX_CLIENTS) {
            clientCount.decrementAndGet();
            throw ApiException.conflict("Tracking connection limit reached; reconnect later");
        }
        var emitter=new SseEmitter(STREAM_TIMEOUT_MS);
        var client=new Client(emitter,System.currentTimeMillis(),new java.util.concurrent.atomic.AtomicReference<>(initial));
        emitter.onCompletion(()->remove(id,client));
        emitter.onTimeout(()->{remove(id,client); emitter.complete();});
        emitter.onError(err->remove(id,client));
        synchronized(client) {
            subscriptions.compute(id,(key,clients)->{
                if(clients==null) clients=ConcurrentHashMap.newKeySet();
                clients.add(client);
                return clients;
            });
            try { emitter.send(SseEmitter.event().name("snapshot").data(initial)); }
            catch(Exception e) { remove(id,client); emitter.complete(); }
        }
        return emitter;
    }

    private void remove(UUID id,Client client) {
        subscriptions.computeIfPresent(id,(key,clients)->{
            if(clients.remove(client)) clientCount.decrementAndGet();
            return clients.isEmpty()?null:clients;
        });
    }

    @Scheduled(fixedDelay=1000)
    void push() {
        long now=System.currentTimeMillis();
        boolean heartbeat=now-lastHeartbeat>=15000;
        if(heartbeat) lastHeartbeat=now;
        // One indexed SQL query per tick, not one query per subscriber.
        Set<UUID> ids = Set.copyOf(subscriptions.keySet());
        Map<UUID,TrackingService.Snapshot> snapshots;
        try { snapshots=service.snapshots(ids); }
        catch(Exception transientFailure) { return; }
        subscriptions.forEach((id,clients)-> {
            if(!ids.contains(id)) return;
            TrackingService.Snapshot s=snapshots.get(id);
            if(s==null) {
                clients.forEach(c -> {remove(id,c); c.emitter().complete();});
                return;
            }
            for(var c:clients) {
                synchronized(c) {
                try {
                    if(now-c.admitted()>STREAM_TIMEOUT_MS) { remove(id,c); c.emitter().complete(); continue; }
                    if(!s.equals(c.last().get())) {
                        c.emitter().send(SseEmitter.event().name("tracking").data(s));
                        c.last().set(s);
                    } else if(heartbeat) {
                        c.emitter().send(SseEmitter.event().comment("heartbeat"));
                    }
                } catch(Exception ex) { remove(id,c); c.emitter().complete(); }
                }
            }
        });
    }
}
