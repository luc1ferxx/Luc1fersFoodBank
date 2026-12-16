import { fieldsOf } from "../api/decode";
import {
  type ActorType,
  type MerchantOrder,
  type OrderStatus,
  ROLES,
  type RiderDelivery,
} from "../api/dto";
import type { FakeState } from "./fakeBackend";
import { publishSignal, restaurantRecipient, riderRecipient } from "./fakeEventSource";
import { USD, orderNoFor } from "./fixtures";
import { type FakeHandler, type FakeRoute, apiError, idParam, json, requestJson } from "./fakeHttp";

/** What the fake's route groups share with the core fake backend. */
export interface FakeContext {
  state: FakeState;
  /** 401 without a session, like `anyRequest().authenticated()`. */
  requireSession: (handler: FakeHandler) => FakeHandler;
  /** 401 without a session, 403 without `role`, like the backend's security config. */
  requireRole: (role: string, handler: FakeHandler) => FakeHandler;
  recordStatusChange: (
    orderId: number,
    fromStatus: OrderStatus | null,
    toStatus: OrderStatus,
    actorType: ActorType,
    reason?: string | null,
  ) => void;
  /** Whether a login (seeded or provisioned) already uses this email. */
  emailRegistered: (email: string) => boolean;
}

/**
 * A paid order in the merchant inbox, with defaults for what a test does not care about.
 * Its `order_no` is the one the customer side shows for the same order id.
 */
export const merchantOrderFixture = (
  overrides: Partial<MerchantOrder> & Pick<MerchantOrder, "order_id">,
): MerchantOrder => ({
  order_no: orderNoFor(overrides.order_id),
  restaurant_id: 1,
  customer_id: 1,
  status: "PAID",
  total_price: 12.78,
  currency: USD,
  items: [{ menu_item_id: 10, menu_item_name: "Whopper", price: 6.39, currency: USD, quantity: 2 }],
  cancel_reason: null,
  paid_at: "2026-10-16T12:00:00",
  accept_by: null,
  updated_at: "2026-10-16T12:00:00",
  ...overrides,
});

/** A delivery of the signed-in rider; `order_no` as in merchantOrderFixture. */
export const deliveryFixture = (
  overrides: Partial<RiderDelivery> & Pick<RiderDelivery, "delivery_id" | "order_id">,
): RiderDelivery => ({
  order_no: orderNoFor(overrides.order_id),
  restaurant_id: 1,
  restaurant_name: "Burger Barn",
  status: "ASSIGNED",
  assigned_at: "2026-10-16T12:10:00",
  picked_up_at: null,
  delivered_at: null,
  ...overrides,
});

const NOW = "2026-10-16T12:30:00";

const forbidden = () => apiError(403, "Access denied", { code: "FORBIDDEN" });

/**
 * /merchant/** (ROLE_MERCHANT): the inbox of the merchant's restaurant in
 * `state.merchantOrders`. Commands are idempotent by state like the backend's: a
 * repeat returns the order unchanged, a wrong state is 409 ORDER_STATUS_CONFLICT.
 * Like the backend, every request re-checks the account: a login without an active
 * `state.user.merchant` gets 403 (replace `state.user` to deactivate mid-session). A
 * command that changes an order signals `merchant.orders` to its restaurant.
 */
export function merchantRoutes({ state, requireRole, recordStatusChange }: FakeContext) {
  const asActiveMerchant = (handler: FakeHandler): FakeHandler =>
    requireRole(ROLES.merchant, (request, match) =>
      state.user?.merchant?.active === true ? handler(request, match) : forbidden(),
    );

  const decide = (
    orderId: number,
    required: OrderStatus,
    target: OrderStatus,
    cancelReason: string | null,
  ) => {
    const order = state.merchantOrders.find((item) => item.order_id === orderId);
    if (!order) {
      return apiError(404, "Order not found", { code: "NOT_FOUND" });
    }
    const repeated =
      order.status === target &&
      (target !== "CANCELLED" || order.cancel_reason?.startsWith("MERCHANT_REJECTED") === true);
    if (repeated) {
      return json(order);
    }
    if (order.status !== required) {
      return apiError(409, `Invalid order status transition: ${order.status} -> ${target}`, {
        code: "ORDER_STATUS_CONFLICT",
      });
    }
    recordStatusChange(orderId, order.status, target, "MERCHANT", cancelReason);
    order.status = target;
    order.accept_by = null;
    order.cancel_reason = cancelReason;
    order.updated_at = NOW;
    // The inbox row changed: the restaurant's other consoles read it again.
    publishSignal(restaurantRecipient(order.restaurant_id), "merchant.orders");
    return json({ ...order });
  };

  const routes: FakeRoute[] = [
    [
      "GET",
      /^\/merchant\/orders(?:\/page)?$/,
      asActiveMerchant((request) => {
        const status = request.query.get("status");
        const limit = Math.max(1, Math.min(Number(request.query.get("limit") ?? "50"), 100));
        const paged = request.path.endsWith("/page");
        const cursor = paged ? request.query.get("cursor") : null;
        const restaurant = state.user?.merchant?.restaurant_id;
        const prefix = `${restaurant}-${status ?? "ALL"}-`;
        if (cursor !== null && !cursor.startsWith(prefix)) {
          return apiError(400, "Invalid merchant orders cursor");
        }
        // Fixtures are newest first. Count from the tail for a stable receipt id even
        // when another order arrives or the cursor's order is accepted.
        const inbox = state.merchantOrders.filter((row) => row.restaurant_id === restaurant);
        const rows = inbox
          .map((order, index) => {
            const id = inbox.length - index;
            const key =
              status === "PAID"
                ? `${order.accept_by ?? "Z"}|${String(id).padStart(10, "0")}`
                : String(1e10 - id).padStart(10, "0");
            return { order, key: prefix + key };
          })
          .filter(
            ({ order, key }) => (!status || order.status === status) && (!cursor || key > cursor),
          )
          .sort((a, b) => (a.key < b.key ? -1 : 1));
        const orders = rows.slice(0, limit).map((row) => row.order);
        return paged
          ? json({
              orders,
              waiting_count: inbox.filter((order) => order.status === "PAID").length,
              next_cursor: rows.length > limit ? rows[limit - 1]?.key : null,
            })
          : json(orders);
      }),
    ],
    [
      "POST",
      /^\/merchant\/orders\/(\d+)\/accept$/,
      asActiveMerchant((_request, match) => decide(idParam(match), "PAID", "ACCEPTED", null)),
    ],
    [
      "POST",
      /^\/merchant\/orders\/(\d+)\/reject$/,
      asActiveMerchant((request, match) => {
        const reason = fieldsOf(requestJson(request), "body").optionalString("reason")?.trim();
        if (!reason) {
          return apiError(400, "Request validation failed", { code: "VALIDATION_FAILED" });
        }
        return decide(idParam(match), "PAID", "CANCELLED", `MERCHANT_REJECTED: ${reason}`);
      }),
    ],
    [
      "POST",
      /^\/merchant\/orders\/(\d+)\/preparing$/,
      asActiveMerchant((_request, match) => decide(idParam(match), "ACCEPTED", "PREPARING", null)),
    ],
  ];
  return routes;
}

/**
 * /rider/** (ROLE_RIDER): `state.riderProfile` and the rider's own deliveries in
 * `state.deliveries`; any other id is 404. Picked-up and delivered are idempotent
 * by state; a wrong state is 409 DELIVERY_STATUS_CONFLICT. Like the backend, every
 * request re-checks the rider: no profile, or `active: false`, is 403 on all of them.
 * A move that changes a delivery signals `rider.deliveries` to the rider.
 */
export function riderRoutes({ state, requireRole }: FakeContext) {
  const withProfile = (handler: FakeHandler): FakeHandler =>
    requireRole(ROLES.rider, (request, match) =>
      state.riderProfile?.active === true ? handler(request, match) : forbidden(),
    );

  const move = (
    deliveryId: number,
    required: RiderDelivery["status"],
    target: RiderDelivery["status"],
  ) => {
    const delivery = state.deliveries.find((item) => item.delivery_id === deliveryId);
    if (!delivery) {
      return apiError(404, "Delivery not found", { code: "NOT_FOUND" });
    }
    if (delivery.status === target) {
      return json(delivery);
    }
    if (delivery.status !== required) {
      return apiError(409, `Invalid delivery status transition: ${delivery.status} -> ${target}`, {
        code: "DELIVERY_STATUS_CONFLICT",
      });
    }
    if (target === "PICKED_UP") {
      // A cancel can commit while the rider still sees an ASSIGNED delivery.
      const order = state.orders.find((item) => item.id === delivery.order_id);
      if (order?.status !== "COMPLETED") {
        if (
          (order?.status !== "ACCEPTED" && order?.status !== "PREPARING") ||
          state.orderPickups.has(delivery.order_id)
        ) {
          return apiError(409, "The order no longer allows pickup", {
            code: "DELIVERY_STATUS_CONFLICT",
          });
        }
        state.orderPickups.set(delivery.order_id, NOW);
      }
      delivery.picked_up_at = NOW;
    } else if (target === "DELIVERED") {
      delivery.delivered_at = NOW;
      if (state.riderProfile) {
        state.riderProfile.active_deliveries = Math.max(
          0,
          state.riderProfile.active_deliveries - 1,
        );
      }
    }
    delivery.status = target;
    if (state.riderProfile) {
      publishSignal(riderRecipient(state.riderProfile.rider_id), "rider.deliveries");
    }
    return json({ ...delivery });
  };

  const routes: FakeRoute[] = [
    ["GET", /^\/rider\/me$/, withProfile(() => json(state.riderProfile))],
    [
      "PUT",
      /^\/rider\/me\/availability$/,
      withProfile((request) => {
        const onDuty = fieldsOf(requestJson(request), "body").boolean("on_duty");
        if (state.riderProfile) {
          state.riderProfile.on_duty = onDuty;
        }
        return json(state.riderProfile);
      }),
    ],
    [
      "GET",
      /^\/rider\/deliveries$/,
      withProfile((request) => {
        const status = request.query.get("status");
        return json(
          state.deliveries.filter((delivery) =>
            status
              ? delivery.status === status
              : delivery.status === "ASSIGNED" || delivery.status === "PICKED_UP",
          ),
        );
      }),
    ],
    [
      "POST",
      /^\/rider\/deliveries\/(\d+)\/picked-up$/,
      withProfile((_request, match) => move(idParam(match), "ASSIGNED", "PICKED_UP")),
    ],
    [
      "POST",
      /^\/rider\/deliveries\/(\d+)\/delivered$/,
      withProfile((_request, match) => move(idParam(match), "PICKED_UP", "DELIVERED")),
    ],
  ];
  return routes;
}
