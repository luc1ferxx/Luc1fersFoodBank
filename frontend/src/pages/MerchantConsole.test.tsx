import { act, screen, waitFor, within } from "@testing-library/react";
import type { UserEvent } from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { currencyCode } from "../api/currency";
import { MERCHANT_POLL_MS } from "../hooks/useMerchantOrders";
import type { AfterSalesStatus } from "../api/dto";
import {
  USD,
  afterSalesCaseFixture,
  apiError,
  deferred,
  idempotencyKeys,
  installFakeBackend,
  json,
  merchantOrderFixture,
  merchantUser,
  orderNoFor,
  requestJson,
} from "../test/fakeBackend";
import { flushPromises, renderApp, resetVisibility, setVisibility } from "../test/helpers";

const DEACTIVATED = "This merchant account is deactivated. Ask an admin to reactivate it.";

/** How the console names an order: its public number, the one the customer sees. */
const orderName = (orderId: number) => `Order #${orderNoFor(orderId)}`;

const card = (orderId: number) => screen.findByRole("article", { name: orderName(orderId) });

/** The merchant login as GET /me shows it once an admin (de)activated the account. */
const withMerchantActive = (active: boolean) => ({
  ...merchantUser,
  merchant: { merchant_id: 3, restaurant_id: 1, restaurant_name: "Burger Barn", active },
});

const merchantBackend = () => {
  const backend = installFakeBackend({ user: merchantUser });
  backend.state.merchantOrders = [
    merchantOrderFixture({ order_id: 7, status: "PAID" }),
    merchantOrderFixture({ order_id: 8, status: "ACCEPTED", total_price: 4.5 }),
  ];
  return backend;
};

/** Every refresh reads both the page and the global PAID count. */
const ordersRequests = (backend: ReturnType<typeof installFakeBackend>) =>
  backend.callsTo("GET", "/merchant/orders/page");

const selectStatus = (user: UserEvent, label: string) =>
  user.selectOptions(screen.getByLabelText("Status"), label);

const openAfterSales = async (user: UserEvent) => {
  await user.click(await screen.findByRole("button", { name: "After-sales" }));
  expect(
    await screen.findByRole("heading", { name: "Burger Barn refund requests" }),
  ).toBeInTheDocument();
};

/** The Orders tab; its name counts the PAID orders ("Orders, 2 to accept"). */
const ordersTab = () =>
  within(screen.getByRole("group", { name: "Merchant sections" })).getByRole("button", {
    name: /^Orders/,
  });

describe("merchant console", () => {
  afterEach(() => {
    resetVisibility();
    vi.useRealTimers();
  });

  it("lists the restaurant's orders and filters them by status", async () => {
    const backend = merchantBackend();
    const user = renderApp();

    expect(await screen.findByRole("heading", { name: "Burger Barn orders" })).toBeInTheDocument();
    const paid = await card(7);
    expect(paid).toHaveTextContent("2 x Whopper · $12.78");
    expect(within(paid).getByRole("button", { name: "Accept" })).toBeEnabled();
    expect(within(await card(8)).getByRole("button", { name: "Mark preparing" })).toBeEnabled();
    expect(ordersRequests(backend)[0]?.url).toBe("/merchant/orders/page?limit=50");

    await selectStatus(user, "Accepted");
    await waitFor(() => expect(screen.queryByRole("article", { name: orderName(7) })).toBeNull());
    expect(await card(8)).toBeInTheDocument();
    expect(ordersRequests(backend).map((call) => call.url)).toContain(
      "/merchant/orders/page?limit=50&status=ACCEPTED",
    );

    await selectStatus(user, "Completed");
    expect(await screen.findByText("No completed orders.")).toBeInTheDocument();
  });

  it("offers only the statuses an order in the inbox can have", async () => {
    merchantBackend();
    renderApp();
    await card(7);

    expect(
      within(screen.getByLabelText("Status"))
        .getAllByRole("option")
        .map((option) => option.textContent),
    ).toEqual(["All orders", "New (paid)", "Accepted", "Preparing", "Completed", "Cancelled"]);
  });

  it("names an order by its public number and falls back to the id without one", async () => {
    const backend = installFakeBackend({ user: merchantUser });
    // Order 6 is from before order numbers reached the inbox: the backend sends none.
    backend.state.merchantOrders = [
      merchantOrderFixture({ order_id: 7, status: "PAID" }),
      merchantOrderFixture({ order_id: 6, order_no: null, status: "PAID" }),
    ];
    const user = renderApp();

    const numbered = await card(7);
    expect(within(numbered).getByText(`Order #${orderNoFor(7)}`)).toBeInTheDocument();
    expect(screen.queryByText("Order #7")).toBeNull();

    const legacy = await screen.findByRole("article", { name: "Order #6" });
    expect(within(legacy).getByText("Order #6")).toBeInTheDocument();
    await user.click(within(legacy).getByRole("button", { name: "Reject" }));
    expect(within(legacy).getByLabelText("Reason for rejecting Order #6")).toBeInTheDocument();
    await user.click(within(legacy).getByRole("button", { name: "Back" }));
    await user.click(within(legacy).getByRole("button", { name: "Accept" }));
    expect(await screen.findByText("Order #6 accepted.")).toBeInTheDocument();
    expect(backend.callsTo("POST", "/merchant/orders/6/accept")).toHaveLength(1);
  });

  it("accepts an order and then marks it as preparing", async () => {
    const backend = merchantBackend();
    const user = renderApp();

    await user.click(within(await card(7)).getByRole("button", { name: "Accept" }));

    expect(await screen.findByText(`${orderName(7)} accepted.`)).toBeInTheDocument();
    const accepted = await card(7);
    expect(
      within(accepted).getByText("Accepted", { selector: ".status-badge" }),
    ).toBeInTheDocument();
    await user.click(within(accepted).getByRole("button", { name: "Mark preparing" }));

    expect(await screen.findByText(`${orderName(7)} marked as preparing.`)).toBeInTheDocument();
    expect(
      within(await card(7)).getByText("Waiting for a rider to pick it up."),
    ).toBeInTheDocument();
    expect(backend.callsTo("POST", "/merchant/orders/7/accept")).toHaveLength(1);
    expect(backend.callsTo("POST", "/merchant/orders/7/preparing")).toHaveLength(1);
    // The commands are idempotent by state on the server and carry no key.
    expect(idempotencyKeys(backend.callsTo("POST", "/merchant/orders/7/accept"))).toEqual([null]);
  });

  it("rejects an order only with a reason", async () => {
    const backend = merchantBackend();
    const user = renderApp();

    const paid = await card(7);
    await user.click(within(paid).getByRole("button", { name: "Reject" }));
    await user.click(within(paid).getByRole("button", { name: "Reject order" }));
    expect(within(paid).getByRole("alert")).toHaveTextContent(
      "Give the customer a reason for the rejection.",
    );
    expect(backend.callsTo("POST", "/merchant/orders/7/reject")).toHaveLength(0);

    await user.type(
      within(paid).getByLabelText(`Reason for rejecting ${orderName(7)}`),
      "  Out of buns  ",
    );
    await user.click(within(paid).getByRole("button", { name: "Reject order" }));

    expect(await screen.findByText(`${orderName(7)} rejected.`)).toBeInTheDocument();
    expect(requestJson(backend.callsTo("POST", "/merchant/orders/7/reject")[0])).toEqual({
      reason: "Out of buns",
    });
    const rejected = await card(7);
    expect(
      within(rejected).getByText("Cancelled", { selector: ".status-badge" }),
    ).toBeInTheDocument();
    expect(rejected).toHaveTextContent("Rejected by the restaurant: Out of buns");
    expect(within(rejected).queryByRole("button", { name: "Accept" })).toBeNull();
  });

  it("goes back from the reject form without calling the backend", async () => {
    const backend = merchantBackend();
    const user = renderApp();

    const paid = await card(7);
    await user.click(within(paid).getByRole("button", { name: "Reject" }));
    await user.click(within(paid).getByRole("button", { name: "Back" }));

    expect(within(paid).getByRole("button", { name: "Accept" })).toBeInTheDocument();
    expect(backend.callsTo("POST", "/merchant/orders/7/reject")).toHaveLength(0);
  });

  it("shows a failed command on its order and lets the merchant retry", async () => {
    const backend = merchantBackend();
    backend.on("POST", "/merchant/orders/7/accept", () =>
      apiError(503, "Order service unavailable", { traceId: "trace-81" }),
    );
    const user = renderApp();

    const paid = await card(7);
    await user.click(within(paid).getByRole("button", { name: "Accept" }));
    expect(await within(paid).findByRole("alert")).toHaveTextContent(
      "503: Order service unavailable Trace trace-81.",
    );
    expect(within(await card(8)).queryByRole("alert")).toBeNull();

    await user.click(within(paid).getByRole("button", { name: "Accept" }));
    expect(await screen.findByText(`${orderName(7)} accepted.`)).toBeInTheDocument();
    expect(within(await card(7)).queryByRole("alert")).toBeNull();
  });

  it("drops a card's error once the list shows that its command went through", async () => {
    const backend = merchantBackend();
    const [lost] = backend.state.merchantOrders;
    if (!lost) {
      throw new Error("missing fixture");
    }
    // Order 7 is accepted, but the answer is lost on the way back. Order 8's command never arrives.
    backend.on("POST", "/merchant/orders/7/accept", () => {
      lost.status = "ACCEPTED";
      return apiError(502, "Bad gateway");
    });
    backend.on("POST", "/merchant/orders/8/preparing", () =>
      apiError(503, "Order service unavailable"),
    );
    const user = renderApp();

    const accepted = await card(7);
    const waiting = await card(8);
    await user.click(within(accepted).getByRole("button", { name: "Accept" }));
    expect(await within(accepted).findByRole("alert")).toHaveTextContent("502: Bad gateway");
    await user.click(within(waiting).getByRole("button", { name: "Mark preparing" }));
    expect(await within(waiting).findByRole("alert")).toHaveTextContent("503:");

    await user.click(screen.getByRole("button", { name: "Refresh" }));
    expect(
      await within(accepted).findByText("Accepted", { selector: ".status-badge" }),
    ).toBeInTheDocument();
    expect(within(accepted).queryByRole("alert")).toBeNull();
    // Order 8 is still in the state its command was sent from.
    expect(within(waiting).getByRole("alert")).toHaveTextContent("503: Order service unavailable");
  });

  it("re-reads the list when an order changed meanwhile (409)", async () => {
    const backend = merchantBackend();
    const user = renderApp();

    const paid = await card(7);
    // The customer cancels before the merchant decides.
    const order = backend.state.merchantOrders[0];
    if (!order) {
      throw new Error("missing fixture");
    }
    order.status = "CANCELLED";
    order.cancel_reason = "CUSTOMER_CANCELLED";
    const readsBefore = ordersRequests(backend).length;

    await user.click(within(paid).getByRole("button", { name: "Accept" }));

    expect(await within(paid).findByRole("alert")).toHaveTextContent(
      "409: Invalid order status transition: CANCELLED -> ACCEPTED",
    );
    await waitFor(() =>
      expect(
        within(paid).getByText("Cancelled", { selector: ".status-badge" }),
      ).toBeInTheDocument(),
    );
    // The refusal says why the command did nothing, so it stays beside the new state.
    expect(within(paid).getByRole("alert")).toHaveTextContent("409:");
    expect(ordersRequests(backend).length).toBe(readsBefore + 1);
    expect(within(paid).queryByRole("button", { name: "Accept" })).toBeNull();
  });

  it("shows a load failure and recovers on Refresh", async () => {
    const backend = merchantBackend();
    backend.on("GET", "/merchant/orders/page", () =>
      apiError(500, "Inbox unavailable", { traceId: "trace-82" }),
    );
    const user = renderApp();

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "500: Inbox unavailable Trace trace-82.",
    );
    expect(screen.queryByText("Loading orders...")).toBeNull();

    await user.click(screen.getByRole("button", { name: "Refresh" }));
    expect(await card(7)).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("drops the response for a status filter the merchant already left", async () => {
    const backend = merchantBackend();
    const slowPaid = deferred();
    backend.on(
      "GET",
      "/merchant/orders/page",
      (request) => {
        const status = request.query.get("status");
        if (status === "PAID") {
          return slowPaid.promise;
        }
        return json({
          orders: backend.state.merchantOrders.filter(
            (order) => !status || order.status === status,
          ),
          waiting_count: 1,
        });
      },
      { once: false },
    );
    const user = renderApp();

    await card(7);
    await selectStatus(user, "New (paid)");
    await selectStatus(user, "Accepted");
    expect(await card(8)).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByRole("article", { name: orderName(7) })).toBeNull());

    // The PAID list arrives after the merchant switched to ACCEPTED.
    await act(async () => {
      slowPaid.resolve(json({ orders: [merchantOrderFixture({ order_id: 7 })], waiting_count: 1 }));
      await slowPaid.promise;
    });
    await flushPromises();

    expect(screen.queryByRole("article", { name: orderName(7) })).toBeNull();
    expect(screen.getByRole("article", { name: orderName(8) })).toBeInTheDocument();
    expect(screen.getByLabelText("Status")).toHaveValue("ACCEPTED");
    expect(
      ordersRequests(backend).find((call) => call.query.get("status") === "PAID")?.signal?.aborted,
    ).toBe(true);
  });

  it("drops a list read that started before a command finished", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = merchantBackend();
    const user = renderApp();

    const paid = await card(7);
    // A poll starts while the order is still PAID and its list read answers late.
    const stalePoll = deferred();
    backend.on("GET", "/merchant/orders/page", () => stalePoll.promise);
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(ordersRequests(backend)).toHaveLength(2));

    await user.click(within(paid).getByRole("button", { name: "Accept" }));
    expect(await screen.findByText(`${orderName(7)} accepted.`)).toBeInTheDocument();

    await act(async () => {
      stalePoll.resolve(
        json({ orders: [merchantOrderFixture({ order_id: 7 })], waiting_count: 1 }),
      );
      await stalePoll.promise;
    });
    await flushPromises();

    expect(within(paid).getByText("Accepted", { selector: ".status-badge" })).toBeInTheDocument();
    expect(within(paid).queryByRole("button", { name: "Accept" })).toBeNull();
    expect(ordersRequests(backend)[1]?.signal?.aborted).toBe(true);
  });

  it("polls every 15 seconds only while the tab is visible", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = merchantBackend();
    renderApp();

    await card(7);
    expect(ordersRequests(backend)).toHaveLength(1);

    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(ordersRequests(backend)).toHaveLength(2));

    setVisibility("hidden");
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS * 4);
    });
    await flushPromises();
    expect(ordersRequests(backend)).toHaveLength(2);

    // Coming back catches up at once, then polling resumes.
    setVisibility("visible");
    await waitFor(() => expect(ordersRequests(backend)).toHaveLength(3));
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(ordersRequests(backend)).toHaveLength(4));
  });

  it("stops polling when auto-refresh is turned off", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = merchantBackend();
    const user = renderApp();

    await card(7);
    await user.click(screen.getByLabelText("Auto-refresh"));
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS * 3);
    });
    await flushPromises();
    expect(ordersRequests(backend)).toHaveLength(1);
  });

  it("reads the orders at once when auto-refresh is turned on again", async () => {
    const backend = merchantBackend();
    const user = renderApp();

    await card(7);
    await user.click(screen.getByLabelText("Auto-refresh"));
    backend.receiveMerchantOrder(merchantOrderFixture({ order_id: 9, status: "PAID" }));
    await flushPromises();
    expect(ordersRequests(backend)).toHaveLength(1);

    await user.click(screen.getByLabelText("Auto-refresh"));
    expect(await card(9)).toBeInTheDocument();
    expect(ordersRequests(backend)).toHaveLength(2);
  });

  it("explains a deactivated merchant account instead of showing the 403", async () => {
    const backend = installFakeBackend({ user: withMerchantActive(false) });
    renderApp();

    expect(await screen.findByText(DEACTIVATED)).toBeInTheDocument();
    await waitFor(() => expect(ordersRequests(backend)).toHaveLength(1));
    await flushPromises();
    expect(screen.queryByRole("alert")).toBeNull();
    expect(screen.queryByText("Loading orders...")).toBeNull();
  });

  it("stops polling once the account is deactivated and recovers on Refresh", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = merchantBackend();
    const user = renderApp();

    const paid = await card(7);
    const regions = screen.getAllByRole("status");
    // An admin deactivates the merchant; the backend answers 403 from the next request.
    backend.state.user = withMerchantActive(false);
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });

    // In a live region that was in the page before it, so screen readers announce it.
    expect(regions).toContain((await screen.findByText(DEACTIVATED)).closest('[role="status"]'));
    expect(screen.queryByRole("alert")).toBeNull();
    expect(within(paid).getByRole("button", { name: "Accept" })).toBeDisabled();
    expect(within(paid).getByRole("button", { name: "Reject" })).toBeDisabled();

    // The notice can be on screen before React ran the cleanup that clears the poll
    // interval (the 403 rendered outside act()); a tick in that gap must not poll either.
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS * 3);
    });
    await flushPromises();
    expect(ordersRequests(backend)).toHaveLength(2);
    expect(screen.getByLabelText("Auto-refresh")).toBeDisabled();

    backend.state.user = withMerchantActive(true);
    await user.click(screen.getByRole("button", { name: "Refresh" }));
    await waitFor(() => expect(screen.queryByText(DEACTIVATED)).toBeNull());
    expect(within(await card(7)).getByRole("button", { name: "Accept" })).toBeEnabled();
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(ordersRequests(backend)).toHaveLength(4));
  });

  it("re-reads the list when a command comes back 403", async () => {
    const backend = merchantBackend();
    const user = renderApp();

    const paid = await card(7);
    backend.state.user = withMerchantActive(false);
    await user.click(within(paid).getByRole("button", { name: "Accept" }));

    expect(await screen.findByText(DEACTIVATED)).toBeInTheDocument();
    expect(within(paid).getByRole("alert")).toHaveTextContent("403: Access denied");
    expect(backend.state.merchantOrders[0]?.status).toBe("PAID");
  });
});

describe("merchant after-sales", () => {
  afterEach(() => {
    resetVisibility();
    vi.useRealTimers();
  });

  /** One request waiting for the merchant (order 101) and one already refunded (order 102). */
  const afterSalesBackend = () => {
    const backend = installFakeBackend({ user: merchantUser });
    backend.state.afterSalesCases = [
      afterSalesCaseFixture({ id: 900, order_id: 101 }),
      afterSalesCaseFixture({
        id: 901,
        order_id: 102,
        status: "REFUNDED",
        merchant_decision: "APPROVED",
        approved_amount: 6.39,
        refunded_amount: 6.39,
        resolution: "MERCHANT_APPROVED",
        deadline_at: null,
      }),
    ];
    return backend;
  };

  /** A row of GET /merchant/after-sales as the backend sends it, for a stale response. */
  const merchantCaseJson = (caseId: number, orderId: number, status: AfterSalesStatus) => ({
    case_id: caseId,
    order_id: orderId,
    order_no: orderNoFor(orderId),
    status,
    reason_code: "QUALITY_ISSUE",
    description: "The burger was cold.",
    lines: [],
    requested_amount: 6.39,
    currency: USD,
    deadline_at: "2099-01-01T00:00:00",
    opened_at: "2026-10-20T12:00:00",
    updated_at: "2026-10-20T12:00:00",
  });

  const caseName = (orderId: number) => `Refund request for Order #${orderNoFor(orderId)}`;

  const requestCard = (orderId: number) =>
    screen.findByRole("article", { name: caseName(orderId) });

  const caseRequests = (backend: ReturnType<typeof installFakeBackend>) =>
    backend.callsTo("GET", "/merchant/after-sales");

  it("lists the restaurant's refund requests on their own tab and filters them by status", async () => {
    const backend = afterSalesBackend();
    const user = renderApp();

    await openAfterSales(user);
    const waiting = await requestCard(101);
    expect(waiting).toHaveTextContent("Waiting for the restaurant");
    expect(waiting).toHaveTextContent("$6.39 requested");
    expect(waiting).toHaveTextContent("1 x Whopper · $6.39");
    expect(waiting).toHaveTextContent("Quality issue: The burger was cold.");
    expect(within(waiting).getByText(/^Your answer due in 23h 5\dm/)).toBeInTheDocument();
    expect(within(waiting).getByRole("button", { name: "Approve refund" })).toBeEnabled();
    const refunded = await requestCard(102);
    expect(refunded).toHaveTextContent("Refunded");
    expect(refunded).toHaveTextContent("Refund$6.39");
    expect(within(refunded).queryByRole("button", { name: "Approve refund" })).toBeNull();
    expect(caseRequests(backend)[0]?.url).toBe("/merchant/after-sales?limit=50");
    // The orders stay with the console: switching tabs does not read them again.
    expect(backend.callsTo("GET", "/merchant/orders/page")).toHaveLength(1);

    await selectStatus(user, "Refunded");
    await waitFor(() => expect(screen.queryByRole("article", { name: caseName(101) })).toBeNull());
    expect(await requestCard(102)).toBeInTheDocument();
    expect(caseRequests(backend).at(-1)?.url).toBe(
      "/merchant/after-sales?limit=50&status=REFUNDED",
    );

    await selectStatus(user, "Platform reviewing");
    expect(
      await screen.findByText('No refund requests in "Platform reviewing".'),
    ).toBeInTheDocument();
  });

  it("approves a refund request without an Idempotency-Key", async () => {
    const backend = afterSalesBackend();
    const user = renderApp();

    await openAfterSales(user);
    await user.click(
      within(await requestCard(101)).getByRole("button", { name: "Approve refund" }),
    );

    expect(
      await screen.findByText(`Order #${orderNoFor(101)}: refund of $6.39 approved.`),
    ).toBeInTheDocument();
    const approved = await requestCard(101);
    expect(approved).toHaveTextContent("Refunding");
    expect(approved).toHaveTextContent("Refund$6.39");
    expect(within(approved).queryByRole("button", { name: "Approve refund" })).toBeNull();
    // The merchant's answers are idempotent by state on the server and carry no key.
    expect(idempotencyKeys(backend.callsTo("POST", "/merchant/after-sales/900/approve"))).toEqual([
      null,
    ]);
  });

  it("rejects a refund request only with a reason", async () => {
    const backend = afterSalesBackend();
    const user = renderApp();

    await openAfterSales(user);
    const waiting = await requestCard(101);
    await user.click(within(waiting).getByRole("button", { name: "Reject" }));
    await user.click(within(waiting).getByRole("button", { name: "Reject request" }));
    expect(within(waiting).getByRole("alert")).toHaveTextContent(
      "Tell the customer why you reject the request.",
    );
    expect(backend.callsTo("POST", "/merchant/after-sales/900/reject")).toHaveLength(0);

    await user.type(
      within(waiting).getByLabelText(
        `Reason for rejecting the refund request of Order #${orderNoFor(101)}`,
      ),
      "  It left the kitchen hot  ",
    );
    await user.click(within(waiting).getByRole("button", { name: "Reject request" }));

    expect(
      await screen.findByText(`Order #${orderNoFor(101)}: refund request rejected.`),
    ).toBeInTheDocument();
    const calls = backend.callsTo("POST", "/merchant/after-sales/900/reject");
    expect(calls.map(requestJson)).toEqual([{ reason: "It left the kitchen hot" }]);
    expect(idempotencyKeys(calls)).toEqual([null]);
    const rejected = await requestCard(101);
    expect(rejected).toHaveTextContent("Not agreed");
    expect(rejected).toHaveTextContent("Your noteIt left the kitchen hot");
    // 48 hours from the rejection; the countdown's clock may lag the fake's by a tick.
    expect(
      within(rejected).getByText(/^Customer can escalate in (1d 23h|2d 0h)/),
    ).toBeInTheDocument();
    expect(within(rejected).queryByRole("button", { name: "Reject" })).toBeNull();
  });

  it("offers a partial refund only below the requested amount", async () => {
    const backend = afterSalesBackend();
    const user = renderApp();

    await openAfterSales(user);
    const waiting = await requestCard(101);
    await user.click(within(waiting).getByRole("button", { name: "Offer partial refund" }));
    const amount = within(waiting).getByLabelText(`Partial refund for Order #${orderNoFor(101)}`);

    await user.type(amount, "6.39");
    await user.click(within(waiting).getByRole("button", { name: "Send offer" }));
    expect(within(waiting).getByRole("alert")).toHaveTextContent(
      "Offer more than $0.00 and less than the requested $6.39.",
    );
    await user.clear(amount);
    await user.type(amount, "3.505");
    await user.click(within(waiting).getByRole("button", { name: "Send offer" }));
    expect(within(waiting).getByRole("alert")).toHaveTextContent(
      "Enter the amount with at most two decimals, like 4.50.",
    );
    expect(backend.callsTo("POST", "/merchant/after-sales/900/offer")).toHaveLength(0);

    await user.clear(amount);
    await user.type(amount, "3.5");
    await user.type(
      within(waiting).getByLabelText("Note for the customer (optional)"),
      "Sorry about that",
    );
    await user.click(within(waiting).getByRole("button", { name: "Send offer" }));

    expect(
      await screen.findByText(`Order #${orderNoFor(101)}: partial refund of $3.50 offered.`),
    ).toBeInTheDocument();
    const calls = backend.callsTo("POST", "/merchant/after-sales/900/offer");
    expect(calls.map(requestJson)).toEqual([{ amount: 3.5, note: "Sorry about that" }]);
    expect(idempotencyKeys(calls)).toEqual([null]);
    const offered = await requestCard(101);
    expect(offered).toHaveTextContent("Partial refund offered");
    expect(offered).toHaveTextContent("Offered$3.50");
    expect(within(offered).getByText(/^Customer's answer due in/)).toBeInTheDocument();
  });

  it("offers only whole amounts for a case in a currency without minor unit", async () => {
    const jpy = currencyCode("JPY");
    const backend = installFakeBackend({ user: merchantUser });
    backend.state.afterSalesCases = [
      afterSalesCaseFixture({
        id: 900,
        order_id: 101,
        requested_amount: 950,
        currency: jpy,
        lines: [
          {
            order_item_id: 1,
            menu_item_name: "Whopper",
            quantity: 1,
            unit_price: 950,
            amount: 950,
            currency: jpy,
          },
        ],
      }),
    ];
    const user = renderApp();

    await openAfterSales(user);
    const waiting = await requestCard(101);
    await user.click(within(waiting).getByRole("button", { name: "Offer partial refund" }));
    const amount = within(waiting).getByLabelText(`Partial refund for Order #${orderNoFor(101)}`);

    // The backend refuses decimals the yen does not have (400).
    await user.type(amount, "4.50");
    await user.click(within(waiting).getByRole("button", { name: "Send offer" }));
    expect(within(waiting).getByRole("alert")).toHaveTextContent(
      "Enter the amount as a whole number, like 5.",
    );
    expect(backend.callsTo("POST", "/merchant/after-sales/900/offer")).toHaveLength(0);

    await user.clear(amount);
    await user.type(amount, "450");
    await user.click(within(waiting).getByRole("button", { name: "Send offer" }));

    expect(
      await screen.findByText(`Order #${orderNoFor(101)}: partial refund of ¥450 offered.`),
    ).toBeInTheDocument();
    const calls = backend.callsTo("POST", "/merchant/after-sales/900/offer");
    expect(calls.map(requestJson)).toEqual([{ amount: 450 }]);
  });

  it("drops a request's error once the list shows that the answer went through", async () => {
    const backend = afterSalesBackend();
    const [lost] = backend.state.afterSalesCases;
    if (!lost) {
      throw new Error("missing fixture");
    }
    backend.on("POST", "/merchant/after-sales/900/approve", () => {
      lost.status = "REFUNDING";
      lost.approved_amount = lost.requested_amount;
      return apiError(502, "Bad gateway");
    });
    const user = renderApp();

    await openAfterSales(user);
    const approved = await requestCard(101);
    await user.click(within(approved).getByRole("button", { name: "Approve refund" }));
    expect(await within(approved).findByRole("alert")).toHaveTextContent("502: Bad gateway");

    await user.click(screen.getByRole("button", { name: "Refresh" }));
    expect(await within(approved).findByText("Refunding")).toBeInTheDocument();
    expect(within(approved).queryByRole("alert")).toBeNull();
  });

  it("re-reads the requests when the case moved on meanwhile (409)", async () => {
    const backend = afterSalesBackend();
    const user = renderApp();

    await openAfterSales(user);
    const waiting = await requestCard(101);
    // The customer withdraws before the merchant answers.
    const current = backend.state.afterSalesCases[0];
    if (!current) {
      throw new Error("missing fixture");
    }
    current.status = "CLOSED";
    current.close_reason = "WITHDRAWN";
    current.deadline_at = null;
    const readsBefore = caseRequests(backend).length;

    await user.click(within(waiting).getByRole("button", { name: "Approve refund" }));

    expect(await within(waiting).findByRole("alert")).toHaveTextContent(
      "409: After-sales case is CLOSED; only PENDING_MERCHANT cases can be approved",
    );
    await waitFor(() => expect(within(waiting).getByText("Closed")).toBeInTheDocument());
    expect(within(waiting).getByRole("alert")).toHaveTextContent("409:");
    expect(caseRequests(backend).length).toBe(readsBefore + 1);
    expect(within(waiting).queryByRole("button", { name: "Approve refund" })).toBeNull();
  });

  it("disables the answers once the merchant's deadline passed", async () => {
    const backend = installFakeBackend({ user: merchantUser });
    backend.state.afterSalesCases = [
      afterSalesCaseFixture({ id: 900, order_id: 101, deadline_at: "2026-01-01T00:00:00" }),
    ];
    const user = renderApp();

    await openAfterSales(user);
    const late = await requestCard(101);
    expect(late).toHaveTextContent("Deadline passed");
    expect(late).toHaveTextContent(
      "The deadline passed: the requested amount is refunded automatically.",
    );
    ["Approve refund", "Offer partial refund", "Reject"].forEach((name) =>
      expect(within(late).getByRole("button", { name })).toBeDisabled(),
    );
  });

  it("reads the requests at once when auto-refresh is turned on again", async () => {
    const backend = afterSalesBackend();
    const user = renderApp();

    await openAfterSales(user);
    await requestCard(101);
    await user.click(screen.getByLabelText("Auto-refresh"));
    backend.state.afterSalesCases.unshift(afterSalesCaseFixture({ id: 902, order_id: 103 }));
    await flushPromises();
    expect(caseRequests(backend)).toHaveLength(1);

    await user.click(screen.getByLabelText("Auto-refresh"));
    expect(await requestCard(103)).toBeInTheDocument();
    expect(caseRequests(backend)).toHaveLength(2);
  });

  it("stops polling the requests once the account is deactivated and recovers on Refresh", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = afterSalesBackend();
    const user = renderApp();

    await openAfterSales(user);
    const waiting = await requestCard(101);
    expect(caseRequests(backend)).toHaveLength(1);
    // An admin deactivates the merchant; the backend answers 403 from the next request.
    backend.state.user = withMerchantActive(false);
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });

    expect(await screen.findByText(DEACTIVATED)).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
    expect(within(waiting).getByRole("button", { name: "Approve refund" })).toBeDisabled();
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS * 3);
    });
    await flushPromises();
    expect(caseRequests(backend)).toHaveLength(2);
    expect(screen.getByLabelText("Auto-refresh")).toBeDisabled();

    backend.state.user = withMerchantActive(true);
    await user.click(screen.getByRole("button", { name: "Refresh" }));
    await waitFor(() => expect(screen.queryByText(DEACTIVATED)).toBeNull());
    expect(
      within(await requestCard(101)).getByRole("button", { name: "Approve refund" }),
    ).toBeEnabled();
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(caseRequests(backend)).toHaveLength(4));
  });

  it("drops the requests for a status filter the merchant already left", async () => {
    const backend = afterSalesBackend();
    const user = renderApp();

    await openAfterSales(user);
    await requestCard(101);
    const slowRefunded = deferred();
    backend.on("GET", "/merchant/after-sales", () => slowRefunded.promise);
    await selectStatus(user, "Refunded");
    await selectStatus(user, "Waiting for the restaurant");
    expect(await requestCard(101)).toBeInTheDocument();

    // The REFUNDED list arrives after the merchant switched to PENDING_MERCHANT.
    await act(async () => {
      slowRefunded.resolve(json([merchantCaseJson(901, 102, "REFUNDED")]));
      await slowRefunded.promise;
    });
    await flushPromises();

    expect(screen.queryByRole("article", { name: caseName(102) })).toBeNull();
    expect(screen.getByLabelText("Status")).toHaveValue("PENDING_MERCHANT");
    expect(
      caseRequests(backend).find((call) => call.query.get("status") === "REFUNDED")?.signal
        ?.aborted,
    ).toBe(true);
  });

  it("drops a list read that started before an answer finished", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = afterSalesBackend();
    const user = renderApp();

    await openAfterSales(user);
    const waiting = await requestCard(101);
    // A poll starts while the request still waits for the merchant and answers late.
    const stalePoll = deferred();
    backend.on("GET", "/merchant/after-sales", () => stalePoll.promise);
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(caseRequests(backend)).toHaveLength(2));

    await user.click(within(waiting).getByRole("button", { name: "Approve refund" }));
    expect(
      await screen.findByText(`Order #${orderNoFor(101)}: refund of $6.39 approved.`),
    ).toBeInTheDocument();

    await act(async () => {
      stalePoll.resolve(json([merchantCaseJson(900, 101, "PENDING_MERCHANT")]));
      await stalePoll.promise;
    });
    await flushPromises();

    expect(within(waiting).getByText("Refunding")).toBeInTheDocument();
    expect(within(waiting).queryByRole("button", { name: "Approve refund" })).toBeNull();
    expect(caseRequests(backend)[1]?.signal?.aborted).toBe(true);
  });
});

describe("merchant orders behind the After-sales tab", () => {
  afterEach(() => {
    resetVisibility();
    vi.useRealTimers();
  });

  it("keeps polling the orders and counts the new ones on the Orders tab", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = merchantBackend();
    const user = renderApp();

    await card(7);
    await waitFor(() => expect(ordersTab()).toHaveAccessibleName("Orders, 1 to accept"));
    await openAfterSales(user);
    expect(ordersRequests(backend)).toHaveLength(1);

    // A customer pays while the merchant reads the refund requests.
    backend.state.merchantOrders.unshift(merchantOrderFixture({ order_id: 9, status: "PAID" }));
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(ordersRequests(backend)).toHaveLength(2));
    await waitFor(() => expect(ordersTab()).toHaveAccessibleName("Orders, 2 to accept"));
    expect(screen.getByRole("heading", { name: "Burger Barn refund requests" })).toBeVisible();
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(ordersRequests(backend)).toHaveLength(3));

    // Back on the Orders tab the new order is on screen; accepting it lowers the count.
    await user.click(ordersTab());
    await user.click(within(await card(9)).getByRole("button", { name: "Accept" }));
    expect(await screen.findByText(`${orderName(9)} accepted.`)).toBeInTheDocument();
    expect(ordersTab()).toHaveAccessibleName("Orders, 1 to accept");
    await user.click(within(await card(7)).getByRole("button", { name: "Accept" }));
    expect(await screen.findByText(`${orderName(7)} accepted.`)).toBeInTheDocument();
    expect(ordersTab()).toHaveAccessibleName("Orders");
    expect(ordersTab().querySelector(".tab-badge")).toBeNull();
  });

  it("reads each page and the full queue count in one request, even outside the PAID filter", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = merchantBackend();
    const user = renderApp();

    await card(7);
    await selectStatus(user, "Accepted");
    await waitFor(() => expect(screen.queryByRole("article", { name: orderName(7) })).toBeNull());
    await waitFor(() =>
      expect(ordersRequests(backend).map((call) => call.url)).toEqual([
        "/merchant/orders/page?limit=50",
        "/merchant/orders/page?limit=50&status=ACCEPTED",
      ]),
    );
    expect(ordersTab()).toHaveAccessibleName("Orders, 1 to accept");

    await openAfterSales(user);
    backend.state.merchantOrders.unshift(merchantOrderFixture({ order_id: 9, status: "PAID" }));
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(ordersTab()).toHaveAccessibleName("Orders, 2 to accept"));
    expect(
      ordersRequests(backend)
        .slice(2)
        .map((call) => call.url),
    ).toEqual(["/merchant/orders/page?limit=50&status=ACCEPTED"]);

    // Under the PAID filter the list is the queue: the count needs no read of its own.
    await user.click(ordersTab());
    await selectStatus(user, "New (paid)");
    expect(await card(9)).toBeInTheDocument();
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(ordersRequests(backend)).toHaveLength(5));
    await flushPromises();
    expect(
      ordersRequests(backend)
        .slice(3)
        .map((call) => call.url),
    ).toEqual([
      "/merchant/orders/page?limit=50&status=PAID",
      "/merchant/orders/page?limit=50&status=PAID",
    ]);
    expect(ordersTab()).toHaveAccessibleName("Orders, 2 to accept");
  });

  it("pages by deadline and shows the full count when more than 50 orders need a decision", async () => {
    const backend = installFakeBackend({ user: merchantUser });
    // One older untimed order and a page of timed orders. The later deadlines tie.
    backend.state.merchantOrders = [
      merchantOrderFixture({ order_id: 52, accept_by: "2099-08-01T11:00:00" }),
      ...Array.from({ length: 50 }, (_, index) =>
        merchantOrderFixture({ order_id: 51 - index, accept_by: "2099-08-01T12:00:00" }),
      ),
      merchantOrderFixture({ order_id: 1 }),
    ];
    const user = renderApp();
    await card(52);
    expect(ordersTab()).toHaveAccessibleName("Orders, 52 to accept");
    await user.click(screen.getByRole("button", { name: "Review queue" }));
    const urgent = await card(52);
    expect(urgent).toHaveTextContent("Accept in");
    expect(screen.getAllByRole("article")[0]).toBe(urgent);
    expect(screen.queryByRole("article", { name: orderName(1) })).toBeNull();
    await user.click(screen.getByRole("button", { name: "Next page" }));
    expect(await card(1)).toHaveTextContent("No recorded acceptance deadline");
    expect(await card(51)).toBeInTheDocument();
    expect(ordersTab()).toHaveAccessibleName("Orders, 52 to accept");
    const cursor = ordersRequests(backend).at(-1)?.query.get("cursor");
    expect(cursor).toBeTruthy();
    await user.click(screen.getByRole("button", { name: "Refresh" }));
    expect(ordersRequests(backend).at(-1)?.query.get("cursor")).toBe(cursor);
    await user.click(screen.getByRole("button", { name: "Previous page" }));
    expect(await card(52)).toBeInTheDocument();
    expect(ordersRequests(backend).at(-1)?.query.has("cursor")).toBe(false);
    await user.click(screen.getByRole("button", { name: "Next page" }));
    await card(1);
    await selectStatus(user, "Completed");
    expect(await screen.findByText("No completed orders.")).toBeInTheDocument();
    expect(ordersRequests(backend).at(-1)?.query.has("cursor")).toBe(false);
    expect(ordersTab()).toHaveAccessibleName("Orders, 52 to accept");
  });

  it("counts the waiting orders a full All page leaves out and lists them oldest first", async () => {
    const backend = installFakeBackend({ user: merchantUser });
    // Newest first: 50 orders the merchant accepted, then two still waiting, order 1 received first.
    backend.state.merchantOrders = [
      ...Array.from({ length: 50 }, (_, index) =>
        merchantOrderFixture({ order_id: 100 + index, status: "ACCEPTED" }),
      ),
      merchantOrderFixture({ order_id: 2, status: "PAID" }),
      merchantOrderFixture({ order_id: 1, status: "PAID" }),
    ];
    const user = renderApp();

    expect(await card(100)).toBeInTheDocument();
    expect(screen.queryByRole("article", { name: orderName(1) })).toBeNull();
    await waitFor(() => expect(ordersTab()).toHaveAccessibleName("Orders, 2 to accept"));

    await selectStatus(user, "New (paid)");
    await waitFor(() =>
      expect(
        screen
          .getAllByRole("article", { name: /^Order #/ })
          .map((article) => article.getAttribute("aria-label")),
      ).toEqual([orderName(1), orderName(2)]),
    );
  });

  it("stops polling the orders once the account is deactivated and recovers on Refresh", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = merchantBackend();
    const user = renderApp();

    await card(7);
    await openAfterSales(user);
    // An admin deactivates the merchant; the backend answers 403 from the next request.
    backend.state.user = withMerchantActive(false);
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });

    expect(await screen.findByText(DEACTIVATED)).toBeInTheDocument();
    await waitFor(() => expect(ordersTab()).toHaveAccessibleName("Orders"));
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS * 3);
    });
    await flushPromises();
    expect(ordersRequests(backend)).toHaveLength(2);

    // The After-sales tab's Refresh checks the orders again too.
    backend.state.user = withMerchantActive(true);
    await user.click(screen.getByRole("button", { name: "Refresh" }));
    await waitFor(() => expect(ordersTab()).toHaveAccessibleName("Orders, 1 to accept"));
    expect(ordersRequests(backend)).toHaveLength(3);
    act(() => {
      vi.advanceTimersByTime(MERCHANT_POLL_MS);
    });
    await waitFor(() => expect(ordersRequests(backend)).toHaveLength(4));
  });
});
