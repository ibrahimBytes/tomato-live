package dev.tomato.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.tomato.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import io.swagger.v3.oas.annotations.Operation;

@RestController
@ConditionalOnProperty(prefix="tomato",name="eval-enabled",havingValue="true")
@RequestMapping("/api/eval")
public class EvalController {
    private final JdbcTemplate jdbc;
    private final TokenService tokens;
    private final boolean enabled;
    public EvalController(JdbcTemplate jdbc, TokenService tokens,
        @Value("${tomato.eval-enabled:false}") boolean enabled) {
        this.jdbc=jdbc; this.tokens=tokens; this.enabled=enabled;
    }
    public record Near(@NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                       @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}
    public record CreateActors(@NotNull @Min(0) @Max(1000) Integer riders,
                               @NotNull @Min(0) @Max(1000) Integer restaurants,
                               @NotNull @Min(0) @Max(1000) Integer customers,
                               @NotNull @Valid Near near,
                               @JsonProperty("rider_capacity") @NotNull @Min(1) @Max(100) Integer riderCapacity) {}
    public record ActorToken(UUID id,String token) {}
    public record RiderToken(UUID id,String token,int capacity) {}
    public record Created(List<RiderToken> riders,List<ActorToken> restaurants,List<ActorToken> customers) {}

    @PostMapping("/actors")
    @Operation(summary="Provision fictional evaluation actors",security={})
    @Transactional
    public Created create(@Valid @RequestBody CreateActors request) {
        if (!enabled) throw ApiException.notFound("Evaluation hook disabled");
        List<RiderToken> riders = new ArrayList<>();
        List<ActorToken> restaurants = new ArrayList<>();
        List<ActorToken> customers = new ArrayList<>();
        List<Object[]> actorRows = new ArrayList<>();
        List<Object[]> riderRows = new ArrayList<>();
        for (int i=0;i<request.riders();i++) {
            UUID id=UUID.randomUUID();
            actorRows.add(new Object[]{id,"RIDER"});
            double lat=Math.max(-90,Math.min(90,request.near().lat()+ThreadLocalRandom.current().nextDouble(-0.003,0.003)));
            double lng=Math.max(-180,Math.min(180,request.near().lng()+ThreadLocalRandom.current().nextDouble(-0.003,0.003)));
            riderRows.add(new Object[]{id,request.riderCapacity(),lat,lng});
            riders.add(new RiderToken(id,tokens.issue(id,"RIDER"),request.riderCapacity()));
        }
        for (int i=0;i<request.restaurants();i++) {
            UUID id=UUID.randomUUID();
            actorRows.add(new Object[]{id,"RESTAURANT"});
            restaurants.add(new ActorToken(id,tokens.issue(id,"RESTAURANT")));
        }
        for (int i=0;i<request.customers();i++) {
            UUID id=UUID.randomUUID();
            actorRows.add(new Object[]{id,"CUSTOMER"});
            customers.add(new ActorToken(id,tokens.issue(id,"CUSTOMER")));
        }
        if (!actorRows.isEmpty()) jdbc.batchUpdate("INSERT INTO actors(id,role) VALUES (?,?)",actorRows);
        if (!riderRows.isEmpty()) jdbc.batchUpdate("INSERT INTO riders(id,capacity,latitude,longitude,last_ping) VALUES (?,?,?,?,now())",riderRows);
        return new Created(riders,restaurants,customers);
    }
}
