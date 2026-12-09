package com.inventory.core.service;

import com.inventory.core.dto.CreateOrderRequest;
import com.inventory.core.entity.Product;
import com.inventory.core.repository.CustomerRepository;
import com.inventory.core.repository.ProductRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fires many concurrent orders at a product with limited stock against a real
 * PostgreSQL instance and checks that the row-level lock (SELECT ... FOR UPDATE)
 * prevents overselling.
 */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        // Nothing listens here; the post-commit callback just logs a failure.
        properties = "orchestrator.callback.url=http://localhost:1/internal/order-completed")
class OrderServiceConcurrencyTest {

    private static final int STOCK = 10;
    private static final int CONCURRENT_ORDERS = 100;

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private OrderService orderService;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void concurrentOrdersNeverOversellLimitedStock() throws Exception {
        Long customerId = customerRepository.findAll().get(0).getId();
        Product product = productRepository.save(Product.builder()
                .name("Concurrency test product")
                .priceCents(1000L)
                .inventoryQuantity(STOCK)
                .sku("CONC-" + UUID.randomUUID())
                .build());

        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejectedForStock = new AtomicInteger();
        ConcurrentLinkedQueue<Throwable> unexpected = new ConcurrentLinkedQueue<>();

        CountDownLatch ready = new CountDownLatch(CONCURRENT_ORDERS);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_ORDERS);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < CONCURRENT_ORDERS; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    orderService.createOrder(new CreateOrderRequest(customerId,
                            List.of(new CreateOrderRequest.OrderItemRequest(product.getId(), 1))));
                    succeeded.incrementAndGet();
                } catch (IllegalArgumentException e) {
                    if (e.getMessage() != null && e.getMessage().startsWith("Insufficient inventory")) {
                        rejectedForStock.incrementAndGet();
                    } else {
                        unexpected.add(e);
                    }
                } catch (Throwable t) {
                    unexpected.add(t);
                }
                return null;
            }));
        }

        assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
        start.countDown(); // release all threads at once
        for (Future<?> f : futures) {
            f.get(120, TimeUnit.SECONDS);
        }
        pool.shutdown();

        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT inventory_quantity FROM products WHERE id = ?", Integer.class, product.getId());
        Integer unitsSold = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM order_items WHERE product_id = ?",
                Integer.class, product.getId());

        System.out.printf("%n[concurrency] %d concurrent orders vs %d units -> %d succeeded, "
                        + "%d rejected (insufficient stock), %d unexpected errors; "
                        + "units sold = %d, remaining stock = %d, oversold = %d%n%n",
                CONCURRENT_ORDERS, STOCK, succeeded.get(), rejectedForStock.get(), unexpected.size(),
                unitsSold, remaining, Math.max(0, unitsSold - STOCK));

        assertThat(unexpected).as("unexpected errors").isEmpty();
        assertThat(succeeded.get()).isEqualTo(STOCK);
        assertThat(rejectedForStock.get()).isEqualTo(CONCURRENT_ORDERS - STOCK);
        assertThat(unitsSold).as("units sold (oversold if > stock)").isEqualTo(STOCK);
        assertThat(remaining).isZero();
    }
}
