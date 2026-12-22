package io.github.luc1ferxx.foodbank.repository;


import io.github.luc1ferxx.foodbank.entity.OrderNotificationEntity;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.ListCrudRepository;


import java.time.LocalDateTime;
import java.util.List;


public interface OrderNotificationRepository extends ListCrudRepository<OrderNotificationEntity, Long> {

    /**
     * Records a notification unless the order already has one of this event type in {@code dedupScope}, and returns
     * the rows inserted: 1 or 0. The scope is empty for an order or delivery event and 'case:' || case id for an
     * after-sales one: the two requests an order can have send the same event types, and each gets its own
     * notifications. Target-less ON CONFLICT so that H2 (PostgreSQL mode) parses it; the id is generated, so the only
     * unique constraint an insert can violate is uq_notification_order_event_scope. A broken foreign key still throws.
     */
    @Modifying
    @Query("""
            INSERT INTO order_notifications (
                order_id,
                customer_id,
                event_type,
                dedup_scope,
                title,
                message,
                created_at
            ) VALUES (
                :orderId,
                :customerId,
                :eventType,
                :dedupScope,
                :title,
                :message,
                :createdAt
            )
            ON CONFLICT DO NOTHING
            """)
    int insertIfAbsent(
            Long orderId,
            Long customerId,
            String eventType,
            String dedupScope,
            String title,
            String message,
            LocalDateTime createdAt
    );


    List<OrderNotificationEntity> findAllByCustomerIdOrderByCreatedAtDesc(Long customerId);


    @Query("""
            SELECT *
            FROM order_notifications
            WHERE customer_id = :customerId
            ORDER BY created_at DESC, id DESC
            LIMIT :limit
            """)
    List<OrderNotificationEntity> findPageByCustomerIdOrderByCreatedAtDesc(Long customerId, int limit);
}
