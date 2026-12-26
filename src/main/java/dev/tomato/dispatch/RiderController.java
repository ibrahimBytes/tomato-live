package dev.tomato.dispatch;

import dev.tomato.auth.Actor;
import dev.tomato.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderController {
    private final RiderLocations locations;
    private final DispatchService dispatch;

    public RiderController(RiderLocations locations, DispatchService dispatch) {
        this.locations=locations; this.dispatch=dispatch;
    }

    public record LocationRequest(@NotNull Double lat, @NotNull Double lng) {}

    private static void requireRider(UUID id) {
        Actor actor=Actor.current();
        actor.require("RIDER");
        actor.requireOwner(id);
    }

    @PostMapping("/{id}/location")
    public Map<String,Object> location(@PathVariable UUID id,@Valid @RequestBody LocationRequest body) {
        requireRider(id);
        locations.update(id,body.lat(),body.lng());
        return Map.of("id",id,"lat",body.lat(),"lng",body.lng(),"online",true);
    }

    @GetMapping("/{id}/offers")
    public Map<String,List<DispatchService.OfferSummary>> offers(@PathVariable UUID id) {
        requireRider(id);
        return Map.of("offers",dispatch.riderOffers(id));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    public Map<String,Object> accept(@PathVariable UUID id,@PathVariable UUID offerId) {
        requireRider(id);
        return dispatch.accept(id,offerId);
    }
}
