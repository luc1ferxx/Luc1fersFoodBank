import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import type { UserEvent } from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import App from "./App";
import {
  type FakeBackend,
  USD,
  afterSalesCaseFixture,
  apiError,
  backendTimestamp,
  demoUser,
  installFakeBackend,
  orderFixture,
  orderNoFor,
} from "./test/fakeBackend";
import { flushPromises, renderApp } from "./test/helpers";

const completedOrder = orderFixture({
  id: 7,
  status: "COMPLETED",
  total_price: 6.39,
  items: [
    {
      id: 5,
      menu_item_id: 10,
      restaurant_id: 1,
      price: 6.39,
      currency: USD,
      quantity: 1,
      menu_item_name: "Whopper",
      menu_item_description: null,
      menu_item_image_url: null,
    },
  ],
});

const signedIn = () => screen.findByText(`${demoUser.first_name} is signed in`);

describe("the after-sales request window", () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it("keeps a request refused for a closed window on the order card, and offers no other", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    const user = renderApp();

    await signedIn();
    await user.click(screen.getByRole("button", { name: "Orders" }));
    await user.click(await screen.findByRole("button", { name: "Request a refund" }));
    const form = screen.getByRole("form", { name: `Refund request for Order #${orderNoFor(7)}` });
    await user.selectOptions(within(form).getByLabelText("Reason"), "LATE_DELIVERY");
    await user.type(within(form).getByLabelText("What went wrong?"), "An hour late");

    // The window closes while the customer is typing.
    backend.state.afterSalesRequestDeadline = backendTimestamp(-1000);
    await user.click(within(form).getByRole("button", { name: "Submit request" }));

    // The 409 reads the overview again, which no longer offers the order: the form goes,
    // and the refusal stays on the order's card.
    await waitFor(() => expect(form).not.toBeInTheDocument());
    const card = screen.getByText(`Order #${orderNoFor(7)}`).closest("article");
    if (!card) {
      throw new Error("No card for order 7");
    }
    expect(within(card).getByRole("alert")).toHaveTextContent(
      `409: The after-sales window of this order closed at ${backend.state.afterSalesRequestDeadline} UTC`,
    );
    expect(screen.queryByRole("button", { name: /Request a refund/ })).toBeNull();
    expect(backend.callsTo("GET", "/after-sales/cases")).toHaveLength(2);
  });

  it("drops a failed request's error when the customer closes the form", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    backend.on("POST", "/orders/7/after-sales", () => apiError(503, "After-sales unavailable"));
    const user = renderApp();

    await signedIn();
    await user.click(screen.getByRole("button", { name: "Orders" }));
    await user.click(await screen.findByRole("button", { name: "Request a refund" }));
    const form = screen.getByRole("form", { name: `Refund request for Order #${orderNoFor(7)}` });
    await user.selectOptions(within(form).getByLabelText("Reason"), "LATE_DELIVERY");
    await user.type(within(form).getByLabelText("What went wrong?"), "An hour late");
    await user.click(within(form).getByRole("button", { name: "Submit request" }));
    expect(await within(form).findByRole("alert")).toHaveTextContent(
      "503: After-sales unavailable",
    );

    // The order is still offered: the error went with the form, and a new form starts clean.
    await user.click(within(form).getByRole("button", { name: "Cancel" }));
    expect(screen.queryByRole("alert")).toBeNull();
    await user.click(screen.getByRole("button", { name: "Request a refund" }));
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("stops offering a request once its window has passed, without reading the overview again", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval", "Date"] });
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    backend.state.afterSalesRequestDeadline = backendTimestamp(30_000);
    render(<App />);

    await signedIn();
    fireEvent.click(screen.getByRole("button", { name: "Orders" }));
    expect(await screen.findByRole("button", { name: "Request a refund" })).toBeInTheDocument();
    // Lets the card arm its clock before the fake time moves.
    await flushPromises();

    // The card checks the window once a minute, on the browser's clock.
    act(() => {
      vi.advanceTimersByTime(60_000);
    });
    expect(screen.queryByRole("button", { name: "Request a refund" })).toBeNull();
    expect(backend.callsTo("GET", "/after-sales/cases")).toHaveLength(1);
  });
});

describe("after-sales commands whose answer was lost", () => {
  const openOrders = async () => {
    const user = renderApp();
    await signedIn();
    await user.click(screen.getByRole("button", { name: "Orders" }));
    return user;
  };

  const refresh = (user: UserEvent) =>
    user.click(
      within(screen.getByRole("region", { name: "Order history" })).getByRole("button", {
        name: "Refresh",
      }),
    );

  /** The backend opens the request of order 7, but the customer sees only the failure. */
  const loseRequest = async (user: UserEvent, backend: FakeBackend) => {
    backend.on("POST", "/orders/7/after-sales", () => {
      backend.state.afterSalesCases = [afterSalesCaseFixture({ id: 900, order_id: 7 })];
      return apiError(502, "Bad gateway");
    });
    await user.click(await screen.findByRole("button", { name: "Request a refund" }));
    const form = screen.getByRole("form", { name: `Refund request for Order #${orderNoFor(7)}` });
    await user.selectOptions(within(form).getByLabelText("Reason"), "LATE_DELIVERY");
    await user.type(within(form).getByLabelText("What went wrong?"), "An hour late");
    await user.click(within(form).getByRole("button", { name: "Submit request" }));
    expect(await within(form).findByRole("alert")).toHaveTextContent("502: Bad gateway");
    return form;
  };

  const withdraw = async (user: UserEvent) => {
    await user.click(screen.getByRole("button", { name: "Withdraw request" }));
    await user.click(screen.getByRole("button", { name: "Withdraw" }));
    return screen.findByRole("button", { name: "Request a refund again (1 left)" });
  };

  it("drops the error of an accepted offer once the case shows it", async () => {
    const backend = installFakeBackend({ user: demoUser });
    const lost = afterSalesCaseFixture({
      id: 900,
      order_id: 7,
      status: "COUNTER_OFFERED",
      offered_amount: 3,
    });
    backend.state.orders = [completedOrder];
    backend.state.afterSalesCases = [lost];
    backend.on("POST", "/after-sales/cases/900/accept-offer", () => {
      lost.status = "REFUNDING";
      lost.approved_amount = 3;
      return apiError(502, "Bad gateway");
    });
    const user = await openOrders();

    await user.click(await screen.findByRole("button", { name: "Accept $3.00" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("502: Bad gateway");

    await refresh(user);
    expect(await screen.findByText("Refunding", { selector: ".status-badge" })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("closes the form of a request that went through, and opens none by itself later", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    const user = await openOrders();
    const form = await loseRequest(user, backend);

    await refresh(user);
    expect(await screen.findByText("Waiting for the restaurant")).toBeInTheDocument();
    expect(form).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();

    // The second request is the customer's to start.
    await withdraw(user);
    expect(screen.queryByRole("form", { name: /^Refund request for/ })).toBeNull();
  });

  it("starts the second request without the refusal of the first one's retry", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    const user = await openOrders();
    const form = await loseRequest(user, backend);

    // Another text is another request, and the first one is already open.
    await user.type(within(form).getByLabelText("What went wrong?"), ", and cold");
    await user.click(within(form).getByRole("button", { name: "Submit request" }));
    await waitFor(() => expect(form).not.toBeInTheDocument());
    expect(screen.getByRole("alert")).toHaveTextContent(
      "409: An after-sales case is already open for this order",
    );

    await user.click(await withdraw(user));
    expect(screen.getByRole("form", { name: /^Refund request for/ })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
  });
});
