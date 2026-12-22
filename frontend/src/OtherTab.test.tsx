import { act, screen, waitFor, within } from "@testing-library/react";
import type { UserEvent } from "@testing-library/user-event";
import { afterEach, describe, expect, it } from "vitest";
import type { CartItem } from "./api/dto";
import {
  type FakeBackend,
  USD,
  apiError,
  customerUser,
  deferred,
  demoUser,
  installFakeBackend,
  json,
  merchantOrderFixture,
  merchantUser,
} from "./test/fakeBackend";
import { flushPromises, renderApp, resetVisibility, setVisibility } from "./test/helpers";

const whopperLine: CartItem = {
  order_item_id: 501,
  menu_item_id: 10,
  restaurant_id: 1,
  menu_item_name: "Whopper",
  menu_item_description: "Flame grilled burger",
  menu_item_image_url: "",
  price: 6.39,
  currency: USD,
  quantity: 1,
};

const isSignedIn = (name: string) => screen.findByText(`${name} is signed in`);

/** Casey's page, which already listens for the tab's return: the effect that reads the cart runs with that one. */
const caseysPage = async (backend: FakeBackend) => {
  await isSignedIn("Casey");
  await waitFor(() => expect(backend.callsTo("GET", "/cart")).toHaveLength(1));
};

/** Starts to fill in the payment form, which is disabled until the cart is read. */
const typeCardholder = async (user: UserEvent) => {
  const cardholder = await screen.findByLabelText("Cardholder name");
  await waitFor(() => expect(cardholder).toBeEnabled());
  await user.type(cardholder, "Casey Customer");
  expect(cardholder).toHaveValue("Casey Customer");
  return cardholder;
};

/** Looks at another tab, where `meanwhile` happens, and comes back to this one. */
const visitAnotherTab = (meanwhile: () => void = () => {}) => {
  setVisibility("hidden");
  meanwhile();
  setVisibility("visible");
};

describe("the browser's other tabs, which share the session", () => {
  afterEach(() => {
    resetVisibility();
  });

  it("opens the workspace of the user who signed in in another tab", async () => {
    const backend = installFakeBackend({ user: merchantUser });
    backend.state.merchantOrders = [merchantOrderFixture({ order_id: 7 })];
    renderApp();
    await screen.findByRole("button", { name: "Accept" });

    visitAnotherTab(() => {
      backend.state.user = customerUser;
    });

    expect(await isSignedIn("Casey")).toBeInTheDocument();
    expect(screen.getByRole("region", { name: "Cart and payment checkout" })).toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "Merchant console" })).toBeNull();
    expect(screen.queryByText(/deactivated/)).toBeNull();
  });

  it("leaves the previous user's payment form behind", async () => {
    const backend = installFakeBackend({ user: customerUser, cartItems: [whopperLine] });
    const user = renderApp();
    await typeCardholder(user);

    visitAnotherTab(() => {
      backend.state.user = demoUser;
    });

    expect(await isSignedIn("Demo")).toBeInTheDocument();
    expect(await screen.findByLabelText("Cardholder name")).toHaveValue("");
  });

  it("changes nothing while the session is still the same user's", async () => {
    const backend = installFakeBackend({ user: customerUser, cartItems: [whopperLine] });
    const user = renderApp();
    const cardholder = await typeCardholder(user);

    visitAnotherTab();
    await waitFor(() => expect(backend.callsTo("GET", "/me")).toHaveLength(2));
    await flushPromises();

    expect(cardholder).toBeInTheDocument();
    expect(cardholder).toHaveValue("Casey Customer");
    expect(backend.callsTo("GET", "/cart")).toHaveLength(1);
  });

  it("asks nothing for a guest", async () => {
    const backend = installFakeBackend();
    renderApp();
    await screen.findByText("Guest browsing");

    visitAnotherTab();
    await flushPromises();
    expect(backend.callsTo("GET", "/me")).toHaveLength(1);
  });

  it("keeps the user when the check fails", async () => {
    const backend = installFakeBackend({ user: customerUser });
    renderApp();
    await caseysPage(backend);

    backend.on("GET", "/me", () => apiError(503, "Service temporarily unavailable"));
    visitAnotherTab();
    await waitFor(() => expect(backend.callsTo("GET", "/me")).toHaveLength(2));
    await flushPromises();
    expect(await isSignedIn("Casey")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("drops the late answer of an older check", async () => {
    const backend = installFakeBackend({ user: customerUser });
    renderApp();
    await caseysPage(backend);
    const slow = deferred();

    // The other tab is the merchant's for a moment, and this check is slow; the next one is quick.
    backend.on("GET", "/me", () => slow.promise);
    visitAnotherTab();
    visitAnotherTab();
    await waitFor(() => expect(backend.callsTo("GET", "/me")).toHaveLength(3));
    await act(async () => {
      slow.resolve(json(merchantUser));
      await slow.promise;
    });
    await flushPromises();
    expect(await isSignedIn("Casey")).toBeInTheDocument();
  });

  it("drops a check that answers during a sign-out", async () => {
    const backend = installFakeBackend({ user: customerUser });
    const user = renderApp();
    await caseysPage(backend);
    const check = deferred();
    const signOut = deferred();
    backend.on("GET", "/me", () => check.promise);
    backend.on("POST", "/logout", () => signOut.promise);

    visitAnotherTab();
    const header = within(screen.getByRole("banner"));
    await user.click(header.getByRole("button", { name: "Logout" }));
    await act(async () => {
      check.resolve(json(merchantUser));
      await check.promise;
    });
    await flushPromises();
    expect(await isSignedIn("Casey")).toBeInTheDocument();

    await act(async () => {
      signOut.resolve(new Response(null, { status: 200 }));
      await signOut.promise;
    });
    expect(await screen.findByText("Signed out.")).toBeInTheDocument();
  });
});
