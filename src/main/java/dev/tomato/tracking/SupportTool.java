package dev.tomato.tracking;

import dev.tomato.auth.Actor;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** The tool is scoped by the authenticated actor, never by a model-supplied order ID. */
@Component
public class SupportTool {
    private final TrackingService tracking;
    public SupportTool(TrackingService tracking) { this.tracking=tracking; }
    public TrackingService.Snapshot getOrderStatus(UUID id, Actor actor) {
        return tracking.authorized(id,actor);
    }
}
