import { act, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { OrderNotification } from "./api/dto";
import { cancelOrder } from "./api/endpoints";
import { PUSH_SIGNAL_COALESCE_MS } from "./hooks/useServerSignals";
import {
  apiError,
  deferred,
  demoUser,
  installFakeBackend,
  orderFixture,
  orderNoFor,
} from "./test/fakeBackend";
import { connectEventStream, flushPromises, renderApp } from "./test/helpers";

const preparing = (id: number, orderId: number): OrderNotification => ({
  id,
  order_id: orderId,
  order_no: orderNoFor(orderId),
  event_type: "order.preparing",
  title: "Preparing your order",
  message: `Order #${orderNoFor(orderId)} is being prepared.`,
  created_at: "2026-10-16T12:00:00",
});

const cardOf = (orderId: number) => {
  const card = screen.getByText(`Order #${orderNoFor(orderId)}`).closest("article");
  if (!card) {
    throw new Error(`no card for order ${orderId}`);
  }
  return card;
};

describe("cancelling an order", () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it("shows the order as it is now when the backend no longer lets the customer cancel it", async () => {
    // Fakes the coalescing window of the signals; the clock still follows real time.
    vi.useFakeTimers({
      toFake: ["setInterval", "clearInterval", "setTimeout", "clearTimeout"],
      shouldAdvanceTime: true,
    });
    const backend = installFakeBackend({ user: demoUser });
    const order = orderFixture({ id: 7, status: "ACCEPTED" });
    backend.state.orders = [order];
    const user = renderApp();

    await screen.findByText(`${demoUser.first_name} is signed in`);
    await connectEventStream();
    await user.click(screen.getByRole("button", { name: "Orders" }));
    const cancel = await screen.findByRole("button", { name: "Cancel order" });
    // The restaurant starts preparing the order before the customer's click arrives.
    order.status = "PREPARING";
    await user.click(cancel);

    const refused = /^409: This order can no longer be cancelled\.$/;
    expect(await screen.findByRole("alert")).toHaveTextContent(refused);
    expect(screen.getByText("PREPARING", { selector: ".status-badge" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Cancel unavailable" })).toBeDisabled();

    // The restaurant's move also writes a notification, whose signal reads the orders again.
    const orderReads = backend.callsTo("GET", "/orders").length;
    act(() => {
      vi.advanceTimersByTime(PUSH_SIGNAL_COALESCE_MS);
    });
    act(() => backend.addNotification(preparing(51, 7)));
    await waitFor(() =>
      expect(backend.callsTo("GET", "/orders").length).toBeGreaterThan(orderReads),
    );
    await flushPromises();
    expect(screen.getByRole("alert")).toHaveTextContent(refused);
  });

  it("keeps a failed cancel on its own order's card while that order can still be cancelled", async () => {
    const backend = installFakeBackend({ user: demoUser });
    const lost = orderFixture({ id: 7, status: "PAID" });
    backend.state.orders = [lost, orderFixture({ id: 8, status: "PAID" })];
    // Order 8's cancel fails before it reaches the order.
    backend.on("POST", "/orders/8/cancel", () => apiError(503, "Service temporarily unavailable"));
    // Order 7's cancel goes through, but its answer is lost on the way back.
    backend.on("POST", "/orders/7/cancel", () => {
      lost.status = "CANCELLED";
      return apiError(502, "Bad gateway");
    });
    const user = renderApp();

    await screen.findByText(`${demoUser.first_name} is signed in`);
    await user.click(screen.getByRole("button", { name: "Orders" }));
    await screen.findAllByRole("button", { name: "Cancel order" });
    await user.click(within(cardOf(8)).getByRole("button", { name: "Cancel order" }));
    expect(await within(cardOf(8)).findByRole("alert")).toHaveTextContent(
      "503: Service temporarily unavailable",
    );

    await user.click(within(cardOf(7)).getByRole("button", { name: "Cancel order" }));
    expect(await within(cardOf(7)).findByRole("alert")).toHaveTextContent("502: Bad gateway");
    // Another order's cancel leaves this one's reason alone.
    expect(within(cardOf(8)).getByRole("alert")).toHaveTextContent("503:");

    // A read shows that order 7's cancel went through after all: its reason no longer applies.
    const history = screen.getByRole("region", { name: "Order history" });
    await user.click(within(history).getByRole("button", { name: "Refresh" }));
    expect(
      await within(cardOf(7)).findByText("CANCELLED", { selector: ".status-badge" }),
    ).toBeInTheDocument();
    expect(within(cardOf(7)).queryByRole("alert")).toBeNull();
    expect(within(cardOf(8)).getByRole("alert")).toHaveTextContent("503:");
  });

  it("keeps each of two running cancels pending until its own answer", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [
      orderFixture({ id: 7, status: "PAID" }),
      orderFixture({ id: 8, status: "PAID" }),
    ];
    const slow = deferred();
    const quick = deferred();
    backend.on("POST", "/orders/7/cancel", () => slow.promise);
    backend.on("POST", "/orders/8/cancel", () => quick.promise);
    const user = renderApp();

    await screen.findByText(`${demoUser.first_name} is signed in`);
    await user.click(screen.getByRole("button", { name: "Orders" }));
    await screen.findAllByRole("button", { name: "Cancel order" });
    await user.click(within(cardOf(7)).getByRole("button", { name: "Cancel order" }));
    await user.click(within(cardOf(8)).getByRole("button", { name: "Cancel order" }));
    expect(within(cardOf(7)).getByRole("button", { name: "Cancelling..." })).toBeDisabled();
    expect(within(cardOf(8)).getByRole("button", { name: "Cancelling..." })).toBeDisabled();

    quick.resolve(apiError(503, "Service temporarily unavailable"));
    expect(await within(cardOf(8)).findByRole("button", { name: "Cancel order" })).toBeEnabled();
    expect(within(cardOf(7)).getByRole("button", { name: "Cancelling..." })).toBeDisabled();
  });

  it("is refused by the fake backend as by the backend", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [
      orderFixture({ id: 7, status: "COMPLETED" }),
      orderFixture({ id: 8, status: "CANCELLED" }),
    ];

    const withoutKey = await fetch("/orders/7/cancel", { method: "POST" });
    const body: unknown = await withoutKey.json();
    expect(withoutKey.status).toBe(400);
    expect(body).toMatchObject({
      code: "BAD_REQUEST",
      message: "Missing request header 'Idempotency-Key'",
    });

    await expect(cancelOrder(7, "cancel-7")).rejects.toMatchObject({
      status: 409,
      code: "CONFLICT",
      message: "Invalid order status transition: COMPLETED -> CANCELLED",
    });
    expect(backend.state.orders[0]?.status).toBe("COMPLETED");
    // A cancelled order answers unchanged.
    expect(await cancelOrder(8, "cancel-8")).toMatchObject({ id: 8, status: "CANCELLED" });
  });
});
