package dev.tomato.orders;

import dev.tomato.auth.Actor;
import dev.tomato.common.ApiException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class OrderDatabaseTest {
    @Container static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    JdbcTemplate db;
    TransactionTemplate tx;
    OrderService service;
    UUID customer, restaurant, rider;
    Actor c,r,d;
    @BeforeEach void setup() {
        var ds = new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        Flyway.configure().dataSource(ds).load().migrate();
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        service = new OrderService(db);
        customer=UUID.randomUUID(); restaurant=UUID.randomUUID(); rider=UUID.randomUUID();
        c=new Actor(customer,"CUSTOMER"); r=new Actor(restaurant,"RESTAURANT"); d=new Actor(rider,"RIDER");
        db.update("INSERT INTO actors(id,role) VALUES(?,'CUSTOMER'),(?,'RESTAURANT'),(?,'RIDER')",
            customer, restaurant,rider);
        db.update("INSERT INTO riders(id,capacity) VALUES(?,2)",rider);
    }
    OrderInput input(String total) {
        return new OrderInput(restaurant,new BigDecimal(total).setScale(2),13.0,79.0,13.1,79.1);
    }
    <T>T transaction(Supplier<T> fn) { return tx.execute(status->fn.get()); }

    @Test void concurrentIdenticalOrderRequestsYieldOneRow() throws Exception {
        var executor=Executors.newFixedThreadPool(2);
        var start=new CountDownLatch(1);
        Callable<OrderService.Created> f=()->{start.await(); return transaction(()->service.create(c,"same",input("500")));};
        try {
            var a=executor.submit(f); var b=executor.submit(f);
            start.countDown();
            var x=a.get(10,TimeUnit.SECONDS); var y=b.get(10,TimeUnit.SECONDS);
            assertEquals(x.order().id(),y.order().id());
            assertNotEquals(x.newlyCreated(),y.newlyCreated());
            assertEquals(1,db.queryForObject("SELECT count(*) FROM orders WHERE customer_id=? AND idempotency_key='same'",Integer.class,customer));
            assertThrows(ApiException.class,()->transaction(()->service.create(c,"same",input("501"))));
        } finally {executor.shutdownNow();}
    }

    @Test void paidGateReadyOutboxAndExactlyOnceRelease() {
        UUID id=transaction(()->service.create(c,"key",input("500"))).order().id();
        assertThrows(ApiException.class,()->transaction(()->service.changeStatus(r,id,"ACCEPTED")));
        assertThrows(ApiException.class,()->transaction(()->service.succeedPayment("wrong-"+id,id,new BigDecimal("499"))));
        var first=transaction(()->service.succeedPayment("good-"+id,id,new BigDecimal("500")));
        var replay=transaction(()->service.succeedPayment("good-"+id,id,new BigDecimal("500")));
        assertFalse(first.duplicate()); assertTrue(replay.duplicate());
        transaction(()->service.changeStatus(r,id,"ACCEPTED"));
        transaction(()->service.changeStatus(r,id,"READY"));
        assertEquals(1,db.queryForObject("SELECT count(*) FROM dispatch_jobs WHERE order_id=?",Integer.class,id));
        assertEquals(1,db.queryForObject("SELECT count(*) FROM event_outbox WHERE order_id=? AND kind='ORDER_READY'",Integer.class,id));
        assertThrows(ApiException.class,()->transaction(()->service.changeStatus(d,id,"PICKED_UP")));
        db.update("UPDATE orders SET rider_id=? WHERE id=?",rider,id);
        db.update("UPDATE riders SET active_count=1 WHERE id=?",rider);
        transaction(()->service.changeStatus(d,id,"PICKED_UP"));
        transaction(()->service.changeStatus(d,id,"DELIVERED"));
        assertEquals(0,db.queryForObject("SELECT active_count FROM riders WHERE id=?",Integer.class,rider));
        assertThrows(ApiException.class,()->transaction(()->service.changeStatus(d,id,"DELIVERED")));
        assertEquals(0,db.queryForObject("SELECT active_count FROM riders WHERE id=?",Integer.class,rider));
    }

    @Test void cannotReadOrMutateAnotherCustomersOrder() {
        UUID id=transaction(()->service.create(c,"key",input("1"))).order().id();
        Actor stranger=new Actor(UUID.randomUUID(),"CUSTOMER");
        assertThrows(ApiException.class,()->service.get(stranger,id));
        assertThrows(ApiException.class,()->transaction(()->service.changeStatus(stranger,id,"CANCELLED")));
        transaction(()->service.changeStatus(c,id,"CANCELLED"));
        assertEquals("CANCELLED",service.get(c,id).status());
    }
}
