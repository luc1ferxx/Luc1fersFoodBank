import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import App from "./App";
import {
  USD,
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
