package com.creator.RetailFlow.sale.service;

import com.creator.RetailFlow.inventory.entity.InventoryLog;
import com.creator.RetailFlow.inventory.entity.InventoryTransactionType;
import com.creator.RetailFlow.inventory.repository.InventoryLogRepository;
import com.creator.RetailFlow.product.entity.Product;
import com.creator.RetailFlow.product.repository.ProductRepository;
import com.creator.RetailFlow.sale.dto.CheckoutItemRequest;
import com.creator.RetailFlow.sale.dto.CheckoutRequest;
import com.creator.RetailFlow.sale.entity.PaymentMethod;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:retailflow-void;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000")
@ActiveProfiles("test")
class SaleVoidConcurrencyTest {

    @Autowired
    private SaleService saleService;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private InventoryLogRepository inventoryLogRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void concurrentVoidRequestsRestoreStockAndWriteEachLogOnce() throws Exception {
        long teaId = createProduct("Tea", "void-demo-tea");
        long coffeeId = createProduct("Coffee", "void-demo-coffee");
        CheckoutRequest checkout = new CheckoutRequest();
        checkout.setPaymentMethod(PaymentMethod.CASH);
        checkout.setItems(List.of(item(coffeeId, 3), item(teaId, 2)));
        long saleId = saleService.checkout(checkout).getId();

        assertThat(stock(teaId)).isEqualTo(8);
        assertThat(stock(coffeeId)).isEqualTo(7);

        CountDownLatch firstHasVoided = new CountDownLatch(1);
        CountDownLatch allowFirstToCommit = new CountDownLatch(1);
        CountDownLatch secondHasStarted = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            // Keep the first transaction open after voidSale returns so the
            // second call overlaps it while both use separate connections.
            TransactionTemplate transaction = new TransactionTemplate(transactionManager);
            Future<?> first = workers.submit(() -> transaction.executeWithoutResult(status -> {
                saleService.voidSale(saleId);
                firstHasVoided.countDown();
                await(allowFirstToCommit);
            }));
            await(firstHasVoided);

            Future<?> second = workers.submit(() -> {
                secondHasStarted.countDown();
                saleService.voidSale(saleId);
            });
            await(secondHasStarted);
            assertThatThrownBy(() -> second.get(400, MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);

            allowFirstToCommit.countDown();
            first.get(10, SECONDS);
            assertThatThrownBy(() -> second.get(10, SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalArgumentException.class)
                    .hasRootCauseMessage("Sale is already voided");
        } finally {
            allowFirstToCommit.countDown();
            workers.shutdownNow();
            workers.awaitTermination(10, SECONDS);
        }

        assertThat(saleService.getById(saleId).isVoided()).isTrue();
        assertThat(stock(teaId)).isEqualTo(10);
        assertThat(stock(coffeeId)).isEqualTo(10);
        assertThat(stockInQuantities(teaId)).containsExactly(2);
        assertThat(stockInQuantities(coffeeId)).containsExactly(3);
    }

    private long createProduct(String name, String barcode) {
        Product product = new Product();
        product.setName(name);
        product.setBarcode(barcode);
        product.setSellingPrice(new BigDecimal("10.00"));
        product.setStock(10);
        product.setMinStock(0);
        return productRepository.save(product).getId();
    }

    private CheckoutItemRequest item(long productId, int quantity) {
        CheckoutItemRequest item = new CheckoutItemRequest();
        item.setProductId(productId);
        item.setQuantity(quantity);
        return item;
    }

    private int stock(long productId) {
        return productRepository.findById(productId).orElseThrow().getStock();
    }

    private List<Integer> stockInQuantities(long productId) {
        return inventoryLogRepository.findByProductIdOrderByCreatedAtDesc(productId).stream()
                .filter(log -> log.getType() == InventoryTransactionType.STOCK_IN)
                .map(InventoryLog::getQuantity)
                .toList();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, SECONDS)) {
                throw new AssertionError("Timed out waiting for a concurrent void request");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for a concurrent void request", interrupted);
        }
    }
}
