package dev.tomato.tracking;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.tomato.auth.Actor;
import dev.tomato.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/support")
public class SupportController {
    private final SupportModel model;
    private final SupportTool tool;
    private final TrackingService tracking;

    public SupportController(SupportModel model, SupportTool tool, TrackingService tracking) {
        this.model=model; this.tool=tool; this.tracking=tracking;
    }

    public record Ask(@JsonProperty("order_id") @JsonAlias("orderId") UUID orderId,
                      @JsonAlias("message") @NotBlank @Size(max=500) String question) {}
    public record Answer(@JsonProperty("order_id") UUID orderId, String answer, String status,
                         @JsonProperty("eta_seconds") Long etaSeconds,
                         @JsonProperty("delay_reason") String delayReason, boolean late,
                         @JsonProperty("tool_used") String toolUsed,
                         @JsonProperty("model_used") boolean modelUsed) {}

    @PostMapping("/ask")
    public Answer ask(@Valid @RequestBody Ask req) {
        var actor=Actor.current();
        actor.require("CUSTOMER","ADMIN");
        UUID id=req.orderId();
        if(id==null && "ADMIN".equals(actor.role())) throw ApiException.badRequest("order_id is required");
        if(id==null) id=tracking.latestOrder(actor);
        tracking.authorized(id,actor); // don't call model for orders outside caller's scope
        var decision=model.decide(req.question());
        // Runtime performs the selected model tool call; deterministic fallback invokes the same tool.
        // Never copy untrusted generated prose: render the response using the actual tool result.
        var s=tool.getOrderStatus(id,actor);
        String answer=render(s,decision.intent());
        return new Answer(id,answer,s.status(),s.etaSeconds(),s.delayReason(),s.late(),"get_order_status",decision.modelUsed());
    }

    static String render(TrackingService.Snapshot s, SupportModel.Intent intent) {
        String place=switch(s.status()) {
            case "PLACED" -> "Your order has been placed.";
            case "ACCEPTED" -> "The restaurant is preparing your order.";
            case "READY" -> s.riderId()==null ? "Your food is ready; dispatch is looking for a rider." : "Your food is ready and a rider has been assigned for pickup.";
            case "PICKED_UP" -> "Your rider has picked up the order.";
            case "DELIVERED" -> "Your order has been delivered.";
            case "CANCELLED" -> "Your order has been cancelled.";
            default -> "The current status is "+s.status()+".";
        };
        String cause=switch(s.delayReason()) {
            case "PAYMENT_DELAY","AWAITING_PAYMENT" -> "Payment is still awaiting confirmation.";
            case "RESTAURANT_ACCEPTANCE_DELAY" -> "The restaurant has not yet accepted the order.";
            case "RESTAURANT_PREPARATION_DELAY" -> "Preparation is taking longer than the expected threshold.";
            case "DISPATCH_DELAY" -> "No rider has been assigned yet.";
            case "RIDER_OFFLINE" -> "The rider's latest location is more than 60 seconds old or missing.";
            case "PICKUP_DELAY" -> "The rider has not yet picked up the ready order.";
            case "DELIVERY_DELAY" -> "Delivery is taking longer than the expected threshold.";
            default -> "No delay has been detected from the available order data.";
        };
        String eta=s.etaSeconds()==null ? " A live ETA is not available yet." :
            " Approximate ETA: "+Math.max(0,(s.etaSeconds()+59)/60)+" minute(s).";
        if("DELIVERED".equals(s.status()) || "CANCELLED".equals(s.status())) eta="";
        return place + (intent==SupportModel.Intent.DELAY ? " "+cause : "") + eta;
    }
}
