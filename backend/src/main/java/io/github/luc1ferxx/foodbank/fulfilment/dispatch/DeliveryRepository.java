package io.github.luc1ferxx.foodbank.fulfilment.dispatch;


import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.ListCrudRepository;


import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;


public interface DeliveryRepository extends ListCrudRepository<DeliveryEntity, Long> {

    /**
     * Records the assignment unless the order already has a delivery, and returns the rows inserted: 1 or 0.
     * Target-less ON CONFLICT so that H2 (PostgreSQL mode) parses it; the only constraint an insert can violate is
     * uq_delivery_order. {@code orderNo} is null for a version 1 order.accepted.
     */
    @Modifying
    @Query("""
            INSERT INTO deliveries (
                order_id,
                order_no,
                customer_id,
                restaurant_id,
                rider_id,
                status,
                assigned_at,
                updated_at
            ) VALUES (
                :orderId,
                :orderNo,
                :customerId,
                :restaurantId,
                :riderId,
                'ASSIGNED',
                :assignedAt,
                :assignedAt
            )
            ON CONFLICT DO NOTHING
            """)
    int insertAssignedIfAbsent(
            Long orderId,
            Long orderNo,
            Long customerId,
            Long restaurantId,
            Long riderId,
            LocalDateTime assignedAt
    );


    /**
     * An order event that carries the order's public number, stale ones included, for an order that already has a
     * delivery: sets the number if the delivery has none (it was created from a version 1 order.accepted). An order's
     * number never changes, so a stored one is never replaced. updated_at stays: the delivery did not change.
     */
    @Modifying
    @Query("""
            UPDATE deliveries
            SET order_no = :orderNo
            WHERE order_id = :orderId
              AND order_no IS NULL
            """)
    int recordOrderNo(Long orderId, Long orderNo);


    @Query("SELECT * FROM deliveries WHERE order_id = :orderId")
    DeliveryEntity findByOrderId(Long orderId);


    @Query("SELECT * FROM deliveries WHERE id = :id FOR UPDATE")
    DeliveryEntity lockById(Long id);


    @Query("SELECT * FROM deliveries WHERE order_id = :orderId FOR UPDATE")
    DeliveryEntity lockByOrderId(Long orderId);


    /**
     * A delivery of this rider, locked; null for another rider's delivery as for one that does not exist.
     */
    @Query("SELECT * FROM deliveries WHERE id = :id AND rider_id = :riderId FOR UPDATE")
    DeliveryEntity lockByIdAndRiderId(Long id, Long riderId);


    /**
     * The rider's deliveries in one of {@code statuses}, newest first. idx_deliveries_rider_status (rider_id, status)
     * finds them but holds no sort column, so the rider's rows in those statuses are sorted before the limit.
     */
    @Query("""
            SELECT *
            FROM deliveries
            WHERE rider_id = :riderId
              AND status IN (:statuses)
            ORDER BY assigned_at DESC, id DESC
            LIMIT :limit
            """)
    List<DeliveryEntity> findByRiderIdAndStatuses(Long riderId, Collection<String> statuses, int limit);


    /** Newest first by id, the order of assigned_at but for inserts of the same moment; assigned_at has no index. */
    @Query("""
            SELECT *
            FROM deliveries
            ORDER BY id DESC
            LIMIT :limit
            """)
    List<DeliveryEntity> findRecent(int limit);


    /**
     * Moves the delivery to another rider while it still has {@code expectedRiderId} and is open: a compare-and-set on
     * what the caller read under the row lock. Returns the rows changed, 1, or 0 when the row no longer matches
     * (checked with {@link io.github.luc1ferxx.foodbank.statemachine.CompareAndSet}).
     */
    @Modifying
    @Query("""
            UPDATE deliveries
            SET rider_id = :riderId,
                updated_at = :updatedAt
            WHERE id = :id
              AND rider_id = :expectedRiderId
              AND status IN ('ASSIGNED', 'PICKED_UP')
            """)
    int compareAndSetRider(Long id, Long expectedRiderId, Long riderId, LocalDateTime updatedAt);


    /**
     * Moves the delivery from {@code expectedStatus} to {@code status} while it still has {@code expectedRiderId}: a
     * compare-and-set on what the caller read under the row lock. The timestamps are written as given. Returns the rows
     * changed, 1, or 0 when the row no longer matches (checked with
     * {@link io.github.luc1ferxx.foodbank.statemachine.CompareAndSet}).
     */
    @Modifying
    @Query("""
            UPDATE deliveries
            SET status = :status,
                picked_up_at = :pickedUpAt,
                delivered_at = :deliveredAt,
                cancelled_at = :cancelledAt,
                updated_at = :updatedAt
            WHERE id = :id
              AND status = :expectedStatus
              AND rider_id = :expectedRiderId
            """)
    int compareAndSetStatus(
            Long id,
            String expectedStatus,
            Long expectedRiderId,
            String status,
            LocalDateTime pickedUpAt,
            LocalDateTime deliveredAt,
            LocalDateTime cancelledAt,
            LocalDateTime updatedAt
    );
}
