package dev.tomato;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tomato.common.IdleWake;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real HTTP contract tests against Postgres and Redis, never mocked assignment logic.
 * Testcontainers runs these locally/CI with Docker; external mode lives below for environments without Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
class IntegrationTest extends ApiContractChecks {
    @Container static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource static void services(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.url", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
    }
}

/** Opt-in alternate runner; use disposable real DB/Redis, NOT production. */
@EnabledIfEnvironmentVariable(named = "TOMATO_TEST_EXTERNAL", matches = "true")
class ExternalIntegrationTest extends ApiContractChecks {
    @DynamicPropertySource static void services(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("TEST_DATABASE_URL"));
        registry.add("spring.datasource.username", () -> System.getenv("TEST_DATABASE_USER"));
        registry.add("spring.datasource.password", () -> System.getenv("TEST_DATABASE_PASSWORD"));
        registry.add("spring.data.redis.url", () -> System.getenv("TEST_REDIS_URL"));
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "tomato.eval-enabled=true", "tomato.webhook-secret=whsec_aiopen_r2_test",
        "tomato.jwt-secret=test-only-secret-1234567890123456789", "tomato.ai-api-key=",
        "tomato.idle-aware-enabled=true"})
abstract class ApiContractChecks {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired IdleWake idleWake;
    @Autowired Environment environment;
    @Autowired PlatformTransactionManager txManager;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final double LAT = 13.6288, LNG = 79.4192;
    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    record Response(int code, JsonNode body) {
        boolean ok() { return code >= 200 && code < 300; }
    }
    record Actor(String id, String token) {}
    record Actors(List<Actor> riders, Actor restaurant, Actor customer, Actor other) {}

    // Test suite is intentionally destructive to disposable DB tables only.
    @BeforeEach void clean() throws InterruptedException {
        // The live dispatch scheduler can be holding a row/table lock while the
        // disposable test fixture requests a truncate. Retry only PostgreSQL's
        // transient lock failure; this is test cleanup, not an API operation.
        for (int attempt = 0; ; attempt++) {
            try { jdbc.execute("TRUNCATE actors CASCADE"); return; }
            catch (org.springframework.dao.PessimisticLockingFailureException ex) {
                if (attempt >= 5) throw ex;
                Thread.sleep(100L * (attempt + 1));
            }
        }
    }

    @Test void idleWorkersWakeOnCommittedReadyAndSleepAgain() throws Exception {
        awaitIdle();
        Actors a=actors(1,1);
        Actor rider=a.riders.getFirst();
        assertTrue(location(rider,rider,LAT,LNG).ok());
        long generation=idleWake.generation();
        // Idle authenticated offer polls must not wake database schedulers.
        for(int i=0;i<5;i++) {
            assertTrue(get("/api/riders/"+rider.id+"/offers",rider).ok());
            Thread.sleep(200);
        }
        assertEquals(generation,idleWake.generation());
        assertTrue(idleWake.idle(IdleWake.Lane.JOBS));
        assertTrue(idleWake.idle(IdleWake.Lane.OUTBOX));
        assertTrue(idleWake.idle(IdleWake.Lane.OFFERS));
        String order=ready(a);
        String offer=awaitOffer(rider,order,Duration.ofSeconds(15));
        assertNotNull(offer,"committed READY must wake idle dispatcher");
        assertFalse(idleWake.idle(IdleWake.Lane.JOBS),"future offer expiry keeps queue active");
        assertTrue(accept(rider,offer).ok());
        assertTrue(status(order,rider,"PICKED_UP").ok());
        assertTrue(status(order,rider,"DELIVERED").ok());
        awaitIdle();
    }

    private void awaitIdle() throws InterruptedException { awaitIdle(idleWake); }
    private void awaitIdle(IdleWake wake) throws InterruptedException {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        while(System.nanoTime()<end) {
            if (Arrays.stream(IdleWake.Lane.values()).allMatch(wake::idle)) return;
            Thread.sleep(100);
        }
        fail("Expected all durable work lanes to become idle");
    }

    @Test void pendingJobSurvivesUnavailableRiderAndDispatchesAfterPing() throws Exception {
        awaitIdle();
        Actors a=actors(1,1);
        Actor rider=a.riders.getFirst();
        jdbc.update("UPDATE riders SET last_ping=clock_timestamp()-interval '61 seconds' WHERE id=?::uuid",rider.id);
        String order=ready(a);
        // The empty candidate pool is not an empty durable queue.
        Thread.sleep(900);
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM dispatch_jobs WHERE order_id=?::uuid",Integer.class,order));
        assertFalse(idleWake.idle(IdleWake.Lane.JOBS));
        Response noOffers=get("/api/riders/"+rider.id+"/offers",rider);
        assertTrue(noOffers.ok());
        assertEquals(0,noOffers.body().path("offers").size());
        assertTrue(location(rider,rider,LAT,LNG).ok());
        String offer=awaitOffer(rider,order,Duration.ofSeconds(15));
        assertNotNull(offer,"location update must make pending work dispatch");
        assertTrue(accept(rider,offer).ok());
        assertEquals(1,jdbc.queryForObject("SELECT active_count FROM riders WHERE id=?::uuid",Integer.class,rider.id));
        assertTrue(status(order,rider,"PICKED_UP").ok());
        assertTrue(status(order,rider,"DELIVERED").ok());
        assertEquals(0,jdbc.queryForObject("SELECT active_count FROM riders WHERE id=?::uuid",Integer.class,rider.id));
        awaitIdle();
    }

    @Test void freshApplicationRecoversPersistedReadyJobWithoutOriginalLocalWake() throws Exception {
        awaitIdle();
        Actors a=actors(1,1);
        Actor rider=a.riders.getFirst();
        assertTrue(location(rider,rider,LAT,LNG).ok());
        String order=paidAccepted(a);
        long before=idleWake.generation();
        // Simulate a process losing its local wake after durable READY commit.
        // No public API can write this fixture; this is a disposable test DB only.
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            jdbc.update("UPDATE orders SET status='READY',updated_at=clock_timestamp() WHERE id=?::uuid",order);
            jdbc.update("INSERT INTO dispatch_jobs(order_id,run_after) VALUES (?::uuid,clock_timestamp())",order);
            jdbc.update("INSERT INTO event_outbox(kind,order_id) VALUES ('ORDER_READY',?::uuid)",order);
        });
        Thread.sleep(700);
        assertEquals(before,idleWake.generation());
        assertTrue(idleWake.idle(IdleWake.Lane.JOBS));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id=?::uuid",Integer.class,order));

        // Start a fresh application against the same persisted DB/Redis, with
        // an entirely new generation counter and closed/unused original lanes.
        // This tests startup recovery without relying on an HTTP READY callback.
        Map<String,Object> props=new HashMap<>();
        for(String key:List.of("spring.datasource.url","spring.datasource.username","spring.datasource.password",
                "spring.data.redis.url","tomato.jwt-secret","tomato.webhook-secret")) {
            props.put(key,environment.getRequiredProperty(key));
        }
        props.put("server.port",0);
        props.put("tomato.idle-aware-enabled",true);
        props.put("tomato.eval-enabled",true);
        props.put("tomato.ai-api-key","");
        props.put("spring.datasource.hikari.minimum-idle",0);
        props.put("spring.datasource.hikari.maximum-pool-size",5);
        int originalPort=port;
        try(var fresh=new SpringApplicationBuilder(TomatoApplication.class)
                .initializers(ctx->ctx.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("recovery-test",props))).run()) {
            port=((ServletWebServerApplicationContext)fresh).getWebServer().getPort();
            IdleWake freshWake=fresh.getBean(IdleWake.class);
            assertNotSame(idleWake,freshWake);
            String offer=awaitOffer(rider,order,Duration.ofSeconds(20));
            assertNotNull(offer,"fresh process must recover persisted due job");
            assertTrue(accept(rider,offer).ok());
            assertEquals(rider.id,jdbc.queryForObject("SELECT rider_id::text FROM orders WHERE id=?::uuid",String.class,order));
            assertTrue(status(order,rider,"PICKED_UP").ok());
            assertTrue(status(order,rider,"DELIVERED").ok());
            awaitIdle(freshWake);
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id=?::uuid AND status='ACCEPTED'",Integer.class,order));
        } finally { port=originalPort; }
        assertEquals(before,idleWake.generation(),"original context remained idle");
    }

    @Test void apiDocumentationIncludesRequiredContracts() throws Exception {
        var docs=HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/docs"))
                .timeout(Duration.ofSeconds(10)).GET().build(),HttpResponse.BodyHandlers.discarding());
        assertTrue(docs.statusCode()>=200 && docs.statusCode()<400,"/docs must resolve or redirect");
        Response spec=get("/v3/api-docs",null);
        assertTrue(spec.ok(),spec.toString());
        for(String path:List.of("/api/orders","/api/orders/{id}/status","/api/riders/{id}/location",
                "/api/riders/{id}/offers","/api/riders/{id}/offers/{offerId}/accept",
                "/api/orders/{id}","/api/orders/{id}/track","/api/payments/webhook",
                "/api/eval/actors","/api/support/ask")) {
            assertTrue(spec.body().path("paths").has(path),path+" missing from OpenAPI");
        }
    }

    @Test void authCreationAndPaymentStateMachine() throws Exception {
        Actors a = actors(1, 1);
        var payload = orderBody(a.restaurant);
        String key = UUID.randomUUID().toString();
        assertEquals(401, post("/api/orders", null, payload, Map.of("Idempotency-Key", key)).code());
        assertFalse(post("/api/orders", a.riders.getFirst(), payload, Map.of("Idempotency-Key", key)).ok());
        Response created = post("/api/orders", a.customer, payload, Map.of("Idempotency-Key", key));
        assertTrue(created.ok(), created.toString());
        String order = created.body().path("id").asText();
        assertEquals("PLACED", created.body().path("status").asText());
        assertEquals(125, created.body().path("total").asInt());
        Response replay = post("/api/orders", a.customer, payload, Map.of("Idempotency-Key", key));
        assertTrue(replay.ok(), replay.toString());
        assertEquals(order, replay.body().path("id").asText());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM orders", Integer.class));
        var changed = new LinkedHashMap<>(payload);
        changed.put("total", 126);
        assertFalse(post("/api/orders", a.customer, changed, Map.of("Idempotency-Key", key)).ok());
        assertFalse(get("/api/orders/" + order, a.other).ok(), "another customer may not view order");
        assertFalse(status(order, a.restaurant, "READY").ok(), "PLACED may not skip ACCEPTED");
        assertFalse(status(order, a.restaurant, "ACCEPTED").ok(), "unpaid cannot accept");
        assertFalse(status(order, a.customer, "ACCEPTED").ok(), "customer may not accept");

        String event = UUID.randomUUID().toString();
        String raw = paymentBody(event, order);
        long now = Instant.now().getEpochSecond();
        assertFalse(webhook(raw, now, "0".repeat(64)).ok());
        long stale = now - 3600;
        assertFalse(webhook(raw, stale, signature(stale, raw)).ok());
        Response success = webhook(raw, now, signature(now, raw));
        assertTrue(success.ok(), success.toString());
        // Idempotent replay may be acknowledged or rejected; it must not insert a second event.
        webhook(raw, now, signature(now, raw));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM payment_events WHERE order_id=?::uuid", Integer.class, order));
        assertTrue(status(order, a.restaurant, "ACCEPTED").ok());
        assertTrue(status(order, a.restaurant, "READY").ok());
        assertFalse(status(order, a.restaurant, "DELIVERED").ok());
    }

    @Test void locationValidationNearestRiderAndSameOrderRace() throws Exception {
        Actors a = actors(2, 2);
        Actor near = a.riders.get(0), far = a.riders.get(1);
        assertFalse(location(near, a.customer, LAT, LNG).ok());
        assertFalse(location(near, near, 91, LNG).ok());
        assertTrue(location(near, near, LAT, LNG).ok());
        assertTrue(location(far, far, LAT + .03, LNG).ok());
        String order = ready(a);
        String offer = awaitOffer(near, order, Duration.ofSeconds(15));
        assertNotNull(offer, "nearest rider should receive offer");
        List<Response> results = race(8, () -> accept(near, offer));
        assertTrue(results.stream().anyMatch(Response::ok), results.toString());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id=?::uuid AND status='ACCEPTED'",Integer.class, order));
        assertEquals(near.id, jdbc.queryForObject("SELECT rider_id::text FROM orders WHERE id=?::uuid",String.class,order));
        assertEquals(1, jdbc.queryForObject("SELECT active_count FROM riders WHERE id=?::uuid",Integer.class,near.id));
        assertTrue(status(order, near, "PICKED_UP").ok());
        assertTrue(status(order, near, "DELIVERED").ok());
        assertEquals(0, jdbc.queryForObject("SELECT active_count FROM riders WHERE id=?::uuid",Integer.class,near.id));
    }

    @Test void competingOrdersCannotExceedCapacity() throws Exception {
        Actors a = actors(1, 1);
        Actor rider = a.riders.getFirst();
        assertTrue(location(rider, rider, LAT, LNG).ok());
        String first = ready(a), second = ready(a);
        String firstOffer = awaitOffer(rider, first, Duration.ofSeconds(15));
        if (firstOffer == null) {
            firstOffer = awaitOffer(rider, second, Duration.ofSeconds(3));
            assertNotNull(firstOffer);
        }
        // Ensure an adversarial test even if queue reserves pending slots: create a second pending offer when absent.
        // This is fixture injection into a disposable DB, NOT changing the production worker contract.
        String actualFirst = jdbc.queryForObject("SELECT order_id::text FROM offers WHERE id=?::uuid",String.class,firstOffer);
        String other = actualFirst.equals(first) ? second : first;
        String otherOffer = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO offers(id,order_id,rider_id,expires_at,status) VALUES (?::uuid,?::uuid,?::uuid,now()+interval '30 seconds','PENDING') ON CONFLICT (order_id) WHERE status='PENDING' DO NOTHING",otherOffer,other,rider.id);
        otherOffer = jdbc.queryForObject("SELECT id::text FROM offers WHERE order_id=?::uuid AND status='PENDING'",String.class,other);
        final String offerA = firstOffer, offerB = otherOffer;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            Future<Response> x = pool.submit(() -> { barrier.await(); return accept(rider,offerA); });
            Future<Response> y = pool.submit(() -> { barrier.await(); return accept(rider,offerB); });
            List<Response> responses = List.of(x.get(15,TimeUnit.SECONDS), y.get(15,TimeUnit.SECONDS));
            assertTrue(responses.stream().anyMatch(Response::ok),responses.toString());
        } finally { pool.shutdownNow(); }
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM orders WHERE rider_id=?::uuid",Integer.class,rider.id));
        assertEquals(1, jdbc.queryForObject("SELECT active_count FROM riders WHERE id=?::uuid",Integer.class,rider.id));
    }

    @Test void expiredOfferRejectedAndNextRiderGetsOffer() throws Exception {
        Actors a = actors(2, 1);
        Actor near=a.riders.get(0), next=a.riders.get(1);
        location(near,near,LAT,LNG); location(next,next,LAT+.002,LNG);
        String order=ready(a);
        String offer=awaitOffer(near,order,Duration.ofSeconds(15));
        assertNotNull(offer);
        // Simulate 30s clock elapse quickly without flaky wall-clock waiting.
        jdbc.update("UPDATE offers SET expires_at=clock_timestamp()-interval '1 second' WHERE id=?::uuid",offer);
        jdbc.update("UPDATE dispatch_jobs SET run_after=clock_timestamp() WHERE order_id=?::uuid",order);
        assertFalse(accept(near,offer).ok(),"late acceptance must fail");
        String nextOffer=awaitOffer(next,order,Duration.ofSeconds(15));
        assertNotNull(nextOffer,"worker must reoffer to next rider");
        assertTrue(accept(next,nextOffer).ok());
        assertEquals(next.id,jdbc.queryForObject("SELECT rider_id::text FROM orders WHERE id=?::uuid",String.class,order));
    }

    @Test void trackingAndSupportAreGroundedInAuthorizedOrder() throws Exception {
        Actors a=actors(1,1);
        Actor rider=a.riders.getFirst();
        assertTrue(location(rider,rider,LAT,LNG).ok());
        String order=ready(a);
        String offer=awaitOffer(rider,order,Duration.ofSeconds(15));
        assertNotNull(offer);
        assertTrue(accept(rider,offer).ok());
        assertFalse(post("/api/support/ask",a.other,Map.of("order_id",order,"question","where is my order?"),Map.of()).ok());
        Response answer=post("/api/support/ask",a.customer,Map.of("order_id",order,"question","where is my order?"),Map.of());
        assertTrue(answer.ok(), answer.toString());
        assertEquals("READY", answer.body().path("status").asText());
        assertEquals("get_order_status", answer.body().path("tool_used").asText());
        assertTrue(answer.body().path("eta_seconds").asLong()>0);
        // Check SSE transport and initial event; close immediately instead of waiting for the streaming timeout.
        var req=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/api/orders/"+order+"/track"))
                .header("Authorization","Bearer "+a.customer.token).header("Accept","text/event-stream").timeout(Duration.ofSeconds(10)).GET().build();
        var stream=HTTP.send(req,HttpResponse.BodyHandlers.ofLines());
        assertEquals(200,stream.statusCode());
        assertTrue(stream.headers().firstValue("content-type").orElse("").contains("text/event-stream"));
        var executor=Executors.newSingleThreadExecutor();
        try(var lines=stream.body()) {
            var f=executor.submit(()->lines.filter(x->x.startsWith("data:")).findFirst().orElseThrow());
            String data=f.get(8,TimeUnit.SECONDS);
            JsonNode snapshot=JSON.readTree(data.substring(5));
            assertEquals(order,snapshot.path("id").asText());
            assertEquals("READY",snapshot.path("status").asText());
            assertTrue(snapshot.path("eta_seconds").asLong()>0);
        } finally {executor.shutdownNow();}
        jdbc.update("UPDATE riders SET last_ping=clock_timestamp()-interval '61 seconds' WHERE id=?::uuid",rider.id);
        Response late=post("/api/support/ask",a.customer,Map.of("order_id",order,"question","why is it late?"),Map.of());
        assertTrue(late.ok());
        assertEquals("RIDER_OFFLINE",late.body().path("delay_reason").asText());
        assertTrue(late.body().path("eta_seconds").isNull());
    }

    private Actors actors(int riders, int capacity) throws Exception {
        Response res=post("/api/eval/actors",null,Map.of("riders",riders,"restaurants",1,"customers",2,"near",Map.of("lat",LAT,"lng",LNG),"rider_capacity",capacity),Map.of());
        assertTrue(res.ok(),res.toString());
        List<Actor> rs=new ArrayList<>();
        for(JsonNode r:res.body().path("riders")) { assertEquals(capacity,r.path("capacity").asInt()); rs.add(actor(r)); }
        return new Actors(rs,actor(res.body().path("restaurants").get(0)),actor(res.body().path("customers").get(0)),actor(res.body().path("customers").get(1)));
    }
    private static Actor actor(JsonNode n){ return new Actor(n.path("id").asText(),n.path("token").asText());}
    private static Map<String,Object> orderBody(Actor restaurant){
        return Map.of("restaurant_id",restaurant.id,"total",125,"pickup",Map.of("lat",LAT,"lng",LNG),"dropoff",Map.of("lat",LAT+.01,"lng",LNG+.01));
    }
    private String ready(Actors a) throws Exception {
        String id=paidAccepted(a);
        assertTrue(status(id,a.restaurant,"READY").ok());
        return id;
    }
    private String paidAccepted(Actors a) throws Exception {
        Response create=post("/api/orders",a.customer,orderBody(a.restaurant),Map.of("Idempotency-Key",UUID.randomUUID().toString()));
        assertTrue(create.ok(),create.toString()); String id=create.body().path("id").asText();
        String raw=paymentBody(UUID.randomUUID().toString(),id); long now=Instant.now().getEpochSecond();
        assertTrue(webhook(raw,now,signature(now,raw)).ok());
        assertTrue(status(id,a.restaurant,"ACCEPTED").ok()); return id;
    }
    private Response location(Actor rider,Actor caller,double lat,double lng) throws Exception{return post("/api/riders/"+rider.id+"/location",caller,Map.of("lat",lat,"lng",lng),Map.of());}
    private Response status(String id,Actor caller,String status) throws Exception{return post("/api/orders/"+id+"/status",caller,Map.of("status",status),Map.of());}
    private Response accept(Actor a,String offer) throws Exception{return post("/api/riders/"+a.id+"/offers/"+offer+"/accept",a,Map.of(),Map.of());}
    private String awaitOffer(Actor rider,String order,Duration timeout) throws Exception{
        long end=System.nanoTime()+timeout.toNanos();
        while(System.nanoTime()<end){
            Response res=get("/api/riders/"+rider.id+"/offers",rider);
            assertTrue(res.ok(),res.toString());
            for(JsonNode o:res.body().path("offers")) if(order.equals(o.path("order_id").asText())) return o.path("offer_id").asText();
            Thread.sleep(100);
        }
        return null;
    }
    private Response webhook(String raw,long timestamp,String sig) throws Exception {
        return request("POST","/api/payments/webhook",null,raw,Map.of("X-Signature","t="+timestamp+",v1="+sig));
    }
    private static String paymentBody(String event,String order) throws Exception {
        return JSON.writeValueAsString(Map.of("id",event,"type","payment.succeeded","data",Map.of("order_id",order,"amount",125)));
    }
    private static String signature(long timestamp,String raw) throws Exception{
        Mac mac=Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((timestamp+"."+raw).getBytes(StandardCharsets.UTF_8)));
    }
    private Response post(String path,Actor actor,Object body,Map<String,String> headers) throws Exception{
        return request("POST",path,actor,JSON.writeValueAsString(body),headers);
    }
    private Response get(String path,Actor actor) throws Exception{return request("GET",path,actor,null,Map.of());}
    private Response request(String method,String path,Actor actor,String body,Map<String,String> headers) throws Exception{
        var builder=HttpRequest.newBuilder(URI.create("http://localhost:"+port+path)).timeout(Duration.ofSeconds(15));
        if(actor!=null) builder.header("Authorization","Bearer "+actor.token);
        headers.forEach(builder::header);
        if(body!=null) builder.header("Content-Type","application/json");
        builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body));
        var res=HTTP.send(builder.build(),HttpResponse.BodyHandlers.ofString());
        return new Response(res.statusCode(),res.body().isBlank()?JSON.nullNode():JSON.readTree(res.body()));
    }
    private static List<Response> race(int n,Callable<Response> operation) throws Exception {
        var pool=Executors.newFixedThreadPool(n);
        try {
            var barrier=new CyclicBarrier(n);
            var futures=new ArrayList<Future<Response>>();
            for(int i=0;i<n;i++) futures.add(pool.submit(()->{barrier.await();return operation.call();}));
            List<Response> responses=new ArrayList<>();
            for(var f:futures) responses.add(f.get(20,TimeUnit.SECONDS));
            return responses;
        } finally {pool.shutdownNow();}
    }
}
