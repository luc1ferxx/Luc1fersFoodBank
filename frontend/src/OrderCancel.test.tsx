import { screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { cancelOrder } from "./api/endpoints";
import { demoUser, installFakeBackend, orderFixture } from "./test/fakeBackend";
import { renderApp } from "./test/helpers";

describe("cancelling an order", () => {
  it("shows the order as it is now when the backend no longer lets the customer cancel it", async () => {
    const backend = installFakeBackend({ user: demoUser });
    const order = orderFixture({ id: 7, status: "ACCEPTED" });
    backend.state.orders = [order];
    const user = renderApp();

    await screen.findByText(`${demoUser.first_name} is signed in`);
    await user.click(screen.getByRole("button", { name: "Orders" }));
    const cancel = await screen.findByRole("button", { name: "Cancel order" });
    // The restaurant starts preparing the order before the customer's click arrives.
    order.status = "PREPARING";
    await user.click(cancel);

    expect(await screen.findByRole("alert")).toHaveTextContent(
      /^409: This order can no longer be cancelled\.$/,
    );
    expect(screen.getByText("PREPARING", { selector: ".status-badge" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Cancel unavailable" })).toBeDisabled();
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
