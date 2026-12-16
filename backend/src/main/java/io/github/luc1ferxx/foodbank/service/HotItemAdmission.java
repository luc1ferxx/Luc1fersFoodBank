package io.github.luc1ferxx.foodbank.service;


import io.github.luc1ferxx.foodbank.exception.HotItemBusyException;
import io.github.luc1ferxx.foodbank.repository.MenuItemRepository.LimitedStock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;


import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;


/**
 * Optional per-JVM cap on checkouts competing for the same item. Only configured, currently limited
 * items participate. This bounds connections queuing for those stock rows, not the total number of
 * requests borrowing a connection. PostgreSQL's conditional updates remain authoritative across JVMs.
 */
@Component
public final class HotItemAdmission {

    private final Map<Long, Semaphore> slots;


    public HotItemAdmission(
            @Value("${app.stock.hot-item-ids:${STOCK_HOT_ITEM_IDS:}}") String ids,
            @Value("${app.stock.hot-item-concurrency:${STOCK_HOT_ITEM_CONCURRENCY:2}}") int concurrency
    ) {
        if (concurrency < 1) {
            throw new IllegalArgumentException("Hot item concurrency must be positive");
        }
        Map<Long, Semaphore> configured = new HashMap<>();
        if (!ids.isBlank()) {
            for (String value : ids.split(",", -1)) {
                long id = Long.parseLong(value.strip());
                if (id < 1 || configured.putIfAbsent(id, new Semaphore(concurrency)) != null) {
                    throw new IllegalArgumentException("Hot item IDs must be distinct positive integers");
                }
            }
        }
        slots = Map.copyOf(configured);
    }


    /** The precheck already returns one row per limited item, ordered by ID. Never wait inside a transaction. */
    void enter(List<LimitedStock> limited) {
        if (slots.isEmpty() || limited.isEmpty()) {
            return;
        }
        List<Semaphore> acquired = new ArrayList<>();
        try {
            for (LimitedStock item : limited) {
                Semaphore slot = slots.get(item.id());
                if (slot != null) {
                    if (!slot.tryAcquire()) {
                        throw new HotItemBusyException();
                    }
                    acquired.add(slot);
                }
            }
            if (!acquired.isEmpty()) {
                // Retain the permits through commit (including when the caller owns the transaction).
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        acquired.forEach(Semaphore::release);
                    }
                });
            }
        } catch (RuntimeException failure) {
            // A later item was full or registration failed. No completion hook owns these permits.
            acquired.forEach(Semaphore::release);
            throw failure;
        }
    }
}
