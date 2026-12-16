package io.github.luc1ferxx.foodbank.fulfilment.merchant;


import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.ListCrudRepository;


import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;


public interface MerchantOrderRepository extends ListCrudRepository<MerchantOrderEntity, Long> {

    /**
     * Adds the inbox row of a paid order unless the order already has one, and returns the rows inserted: 1 or 0.
     * Inbox rows are only shown to the merchant (listings and commands) once they have a paid_at. {@code orderNo} is
     * null for a version 1 event.
     * Target-less ON CONFLICT so that H2 (PostgreSQL mode) parses it; the only constraint an insert can violate is
     * uq_merchant_order_order.
     */
    @Modifying
    @Query("""
            INSERT INTO merchant_orders (
                order_id,
                order_no,
                restaurant_id,
                customer_id,
                status,
                total_price,
                currency,
                items,
                paid_at,
                accept_by,
                created_at,
                updated_at
            ) VALUES (
                :orderId,
                :orderNo,
                :restaurantId,
                :customerId,
                'PAID',
                :totalPrice,
                :currency,
                :items,
                :paidAt,
                :acceptBy,
                :createdAt,
                :createdAt
            )
            ON CONFLICT DO NOTHING
            """)
    int insertPaidOrderIfAbsent(
            Long orderId,
            Long orderNo,
            Long restaurantId,
            Long customerId,
            BigDecimal totalPrice,
            String currency,
            String items,
            LocalDateTime paidAt,
            LocalDateTime createdAt,
            LocalDateTime acceptBy
    );


    /**
     * Adds the inbox row of an order whose later event (order.accepted, order.cancelled, ...) reached the merchant
     * group before its order.paid, with the status that event reports, unless the order already has a row; returns the
     * rows inserted: 1 or 0. The row has no paid_at, so the merchant does not see it until order.paid sets one
     * ({@link #recordPayment}); a replayed order.paid can then no longer add a PAID row for an order that moved on.
     */
    @Modifying
    @Query("""
            INSERT INTO merchant_orders (
                order_id,
                order_no,
                restaurant_id,
                customer_id,
                status,
                total_price,
                currency,
                items,
                cancel_reason,
                created_at,
                updated_at
            ) VALUES (
                :orderId,
                :orderNo,
                :restaurantId,
                :customerId,
                :status,
                :totalPrice,
                :currency,
                :items,
                :cancelReason,
                :createdAt,
                :createdAt
            )
            ON CONFLICT DO NOTHING
            """)
    int insertUnpaidOrderIfAbsent(
            Long orderId,
            Long orderNo,
            Long restaurantId,
            Long customerId,
            String status,
            BigDecimal totalPrice,
            String currency,
            String items,
            String cancelReason,
            LocalDateTime createdAt
    );


    /**
     * order.paid for an order that already has a row: sets its paid_at if a later event created the row first. Its
     * status stays whatever the later events made it.
     */
    @Modifying
    @Query("""
            UPDATE merchant_orders
            SET paid_at = :paidAt,
                updated_at = :updatedAt
            WHERE order_id = :orderId
              AND paid_at IS NULL
            """)
    int recordPayment(Long orderId, LocalDateTime paidAt, LocalDateTime updatedAt);


    /**
     * Any order event that carries the order's public number, stale ones included, for an order that already has a
     * row: sets the number if the row has none (the events that reached it so far were version 1). An order's number
     * never changes, so a stored one is never replaced. updated_at stays: the order did not change.
     */
    @Modifying
    @Query("""
            UPDATE merchant_orders
            SET order_no = :orderNo
            WHERE order_id = :orderId
              AND order_no IS NULL
            """)
    int recordOrderNo(Long orderId, Long orderNo);


    /**
     * Moves an inbox row forward to {@code status}, only from one of {@code fromStatuses}, so that a late or
     * replayed event never moves a row back.
     */
    @Modifying
    @Query("""
            UPDATE merchant_orders
            SET status = :status,
                updated_at = :updatedAt
            WHERE order_id = :orderId
              AND status IN (:fromStatuses)
            """)
    int advanceStatus(Long orderId, Collection<String> fromStatuses, String status, LocalDateTime updatedAt);


    @Modifying
    @Query("""
            UPDATE merchant_orders
            SET status = 'CANCELLED',
                cancel_reason = :cancelReason,
                updated_at = :updatedAt
            WHERE order_id = :orderId
              AND status IN (:fromStatuses)
            """)
    int cancel(Long orderId, Collection<String> fromStatuses, String cancelReason, LocalDateTime updatedAt);


    /**
     * Records the outcome of a merchant command on the row the command locked.
     */
    @Modifying
    @Query("""
            UPDATE merchant_orders
            SET status = :status,
                cancel_reason = :cancelReason,
                updated_at = :updatedAt
            WHERE id = :id
            """)
    int updateStatus(Long id, String status, String cancelReason, LocalDateTime updatedAt);


    @Query("""
            SELECT *
            FROM merchant_orders
            WHERE order_id = :orderId
              AND restaurant_id = :restaurantId
              AND paid_at IS NOT NULL
            FOR UPDATE
            """)
    MerchantOrderEntity lockByOrderIdAndRestaurantId(Long orderId, Long restaurantId);


    @Query("""
            SELECT *
            FROM merchant_orders
            WHERE order_id = :orderId
            """)
    MerchantOrderEntity findByOrderId(Long orderId);


    @Query("""
            SELECT *
            FROM merchant_orders
            WHERE restaurant_id = :restaurantId
              AND paid_at IS NOT NULL
            ORDER BY paid_at DESC, id DESC
            LIMIT :limit
            """)
    List<MerchantOrderEntity> findPageByRestaurantId(Long restaurantId, int limit);


    @Query("""
            SELECT *
            FROM merchant_orders
            WHERE restaurant_id = :restaurantId
              AND status = :status
              AND paid_at IS NOT NULL
            ORDER BY paid_at DESC, id DESC
            LIMIT :limit
            """)
    List<MerchantOrderEntity> findPageByRestaurantIdAndStatus(Long restaurantId, String status, int limit);


    @Query("""
            SELECT *
            FROM merchant_orders
            WHERE restaurant_id = :restaurantId AND paid_at IS NOT NULL
              AND (paid_at, id) < (:paidAt, :id)
            ORDER BY paid_at DESC, id DESC
            LIMIT :limit
            """)
    List<MerchantOrderEntity> findNextPage(Long restaurantId, LocalDateTime paidAt, long id, int limit);


    @Query("""
            SELECT *
            FROM merchant_orders
            WHERE restaurant_id = :restaurantId AND status = :status AND paid_at IS NOT NULL
              AND (paid_at, id) < (:paidAt, :id)
            ORDER BY paid_at DESC, id DESC
            LIMIT :limit
            """)
    List<MerchantOrderEntity> findNextPageByStatus(
            Long restaurantId, String status, LocalDateTime paidAt, long id, int limit);


    // The cursor uses a non-null key even for an order without a deadline. Keep both expressions
    // aligned with the partial index in V20_1. The final id orders ties at database precision.
    String WAITING = """
            FROM merchant_orders
            WHERE restaurant_id = :restaurantId AND status = 'PAID' AND paid_at IS NOT NULL
            """;
    String QUEUE_ORDER = """
            ORDER BY (accept_by IS NULL), COALESCE(accept_by, created_at), id
            LIMIT :limit
            """;


    @Query("SELECT COUNT(*) " + WAITING)
    long countWaiting(Long restaurantId);


    @Query("SELECT * " + WAITING + QUEUE_ORDER)
    List<MerchantOrderEntity> findQueueByRestaurantId(Long restaurantId, int limit);


    @Query("SELECT * " + WAITING + """
              AND ((accept_by IS NULL), COALESCE(accept_by, created_at), id) > (:undated, :at, :id)
            """ + QUEUE_ORDER)
    List<MerchantOrderEntity> findQueueAfter(
            Long restaurantId, boolean undated, LocalDateTime at, long id, int limit);
}
