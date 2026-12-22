import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import type { UserEvent } from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { CartItem, OrderItem } from "./api/dto";
import App from "./App";
import { AFTER_SALES_POLL_MS } from "./hooks/useAfterSales";
import { NOTIFICATION_LIMIT, NOTIFICATION_POLL_MS } from "./hooks/useNotifications";
import { SESSION_EXPIRED_MESSAGE } from "./hooks/useSession";
import {
  afterSalesCaseFixture,
  apiError,
  backendTimestamp,
  deferred,
  demoUser,
  idempotencyKeys,
  installFakeBackend,
  json,
  menusFixture,
  orderFixture,
  orderNoFor,
  rateLimited,
  refundFixture,
  requestJson,
  settleAfterSalesRefund,
  USD,
} from "./test/fakeBackend";
import {
  flushPromises,
  formOf,
  menuCard,
  renderApp,
  resetVisibility,
  setVisibility,
} from "./test/helpers";

const whopperLine: CartItem = {
  order_item_id: 501,
  menu_item_id: 10,
  restaurant_id: 1,
  menu_item_name: "Whopper",
  menu_item_description: "Flame grilled burger",
  menu_item_image_url: "",
  price: 6.39,
  currency: USD,
  quantity: 2,
};

const signedInLabel = () => screen.findByText(`${demoUser.first_name} is signed in`);

const fillPaymentForm = async (user: UserEvent, { cvv = "123" } = {}) => {
  await user.type(screen.getByLabelText("Cardholder name"), "Demo User");
  await user.type(screen.getByLabelText("Card number"), "4242424242424242");
  await user.type(screen.getByLabelText("Expiry"), "1230");
  await user.type(screen.getByLabelText("CVV"), cvv);
};

describe("guest browsing and auth", () => {
  it("lets guests browse restaurants and menu items before signing in", async () => {
    const backend = installFakeBackend();
    const user = renderApp();

    expect(await screen.findByRole("heading", { name: "Burger Barn" })).toBeInTheDocument();
    expect(await screen.findByText("Whopper")).toBeInTheDocument();
    expect(screen.getByText("Guest browsing")).toBeInTheDocument();
    expect(backend.callsTo("GET", "/restaurants")).toHaveLength(1);
    expect(backend.callsTo("GET", "/restaurants/menu")).toHaveLength(0);
    expect(backend.callsTo("GET", "/restaurant/1/menu")).toHaveLength(1);
    expect(backend.callsTo("GET", "/restaurant/2/menu")).toHaveLength(0);
    expect(backend.callsTo("GET", "/restaurant/3/menu")).toHaveLength(0);
    expect(backend.callsTo("GET", "/cart")).toHaveLength(0);
    expect(backend.callsTo("GET", "/after-sales/cases")).toHaveLength(0);
    // A guest's 401 from /me is not an expired session.
    expect(screen.queryByText(SESSION_EXPIRED_MESSAGE)).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /sign in to add/i }));
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Sign in to add menu items to your cart.",
    );
    expect(backend.callsTo("POST", "/cart")).toHaveLength(0);
  });

  it("signs in, loads the session data, and signs out again", async () => {
    const backend = installFakeBackend();
    const user = renderApp();

    await user.type(await screen.findByLabelText("Email"), demoUser.email);
    await user.type(screen.getByLabelText("Password"), "demo123");
    await user.click(screen.getByRole("button", { name: "Sign in" }));

    expect(await signedInLabel()).toBeInTheDocument();
    expect(screen.getByText("Signed in.")).toBeInTheDocument();
    await waitFor(() => {
      expect(backend.callsTo("GET", "/cart")).toHaveLength(1);
      expect(backend.callsTo("GET", "/orders")).toHaveLength(1);
      expect(backend.callsTo("GET", "/notifications")).toHaveLength(1);
    });
    expect(backend.callsTo("POST", "/login")[0]?.body).toBe(
      "username=demo%40example.com&password=demo123",
    );

    await user.click(screen.getByRole("button", { name: "Logout" }));
    expect(await screen.findByText("Signed out.")).toBeInTheDocument();
    expect(screen.getByText("Guest browsing")).toBeInTheDocument();
    expect(screen.getByText("Sign in to load and edit your cart.")).toBeInTheDocument();
  });

  it("shows the backend message when the credentials are rejected", async () => {
    installFakeBackend();
    const user = renderApp();

    await user.type(await screen.findByLabelText("Email"), demoUser.email);
    await user.type(screen.getByLabelText("Password"), "wrong-password");
    await user.click(screen.getByRole("button", { name: "Sign in" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("401: Invalid email or password");
    expect(screen.getByText("Guest browsing")).toBeInTheDocument();
  });

  it("resets the signup form and switches to login after a successful signup", async () => {
    const backend = installFakeBackend();
    renderApp();

    fireEvent.click(await screen.findByRole("button", { name: "Signup" }));
    fireEvent.change(screen.getByLabelText("Email"), { target: { value: "new@example.com" } });
    fireEvent.change(screen.getByLabelText("Password"), { target: { value: "secret123" } });
    fireEvent.change(screen.getByLabelText("First name"), { target: { value: "New" } });
    fireEvent.change(screen.getByLabelText("Last name"), { target: { value: "User" } });
    fireEvent.submit(formOf(screen.getByRole("button", { name: "Create account" })));

    expect(
      await screen.findByText("Account created. Sign in with the new credentials."),
    ).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Sign in" })).toBeInTheDocument();
    expect(backend.callsTo("POST", "/signup")[0]?.body).toBe(
      JSON.stringify({
        email: "new@example.com",
        password: "secret123",
        first_name: "New",
        last_name: "User",
      }),
    );
  });
});

describe("cart and checkout", () => {
  it("adds a menu item to the cart and shows the new quantity", async () => {
    const backend = installFakeBackend({ user: demoUser });
    const user = renderApp();

    await signedInLabel();
    await user.click(await screen.findByRole("button", { name: "Add to cart" }));

    const stepper = await screen.findByLabelText("Whopper quantity");
    expect(within(stepper).getByText("1")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Cart (1)" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Pay $6.39" })).toBeEnabled();
    expect(requestJson(backend.callsTo("POST", "/cart")[0])).toEqual({
      menu_id: 10,
      expected_cart_id: "9007199254740993",
      expected_cart_version: 0,
    });

    await user.click(within(stepper).getByRole("button", { name: "Increase Whopper" }));
    await waitFor(() => expect(within(stepper).getByText("2")).toBeInTheDocument());
    expect(screen.getByRole("button", { name: "Pay $12.78" })).toBeInTheDocument();
    const adds = backend.callsTo("POST", "/cart");
    expect(adds.map(requestJson)).toMatchObject([
      { expected_cart_version: 0 },
      { expected_cart_version: 1 },
    ]);
    expect(new Set(idempotencyKeys(adds)).size).toBe(2);
    // Each add answered with the changed cart: the only read is the one after the sign-in.
    expect(backend.callsTo("GET", "/cart")).toHaveLength(1);
  });

  it("shows the cart a quantity change and a line removal return, without reading it again", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();
    await screen.findByRole("button", { name: "Pay $12.78" });
    const tab = screen.getByRole("region", { name: "Cart and payment checkout" });
    await user.click(within(tab).getByRole("button", { name: "Decrease Whopper" }));
    expect(await screen.findByRole("button", { name: "Pay $6.39" })).toBeInTheDocument();
    await user.click(within(tab).getByRole("button", { name: "Remove Whopper" }));
    expect(await screen.findByRole("button", { name: "Cart (0)" })).toBeInTheDocument();
    expect(backend.callsTo("GET", "/cart")).toHaveLength(1);
  });

  it("runs one cart command at a time, so the next one confirms the version the first returned", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const fries = { id: 11, restaurant_id: 1, name: "Fries", price: 2.5, currency: USD };
    backend.on("GET", "/restaurant/1/menu", () => json([...(menusFixture[1] ?? []), fries]));
    const release = deferred();
    backend.on("POST", "/cart", async (request) => {
      await release.promise;
      return backend.fetch(request.url, {
        method: "POST",
        headers: request.headers,
        body: request.body,
      });
    });
    const user = renderApp();
    await screen.findByRole("button", { name: "Pay $12.78" });
    const tab = screen.getByRole("region", { name: "Cart and payment checkout" });

    await user.click(within(menuCard("Whopper")).getByRole("button", { name: "Increase Whopper" }));
    // Any other command would confirm version 0, which the running add is changing.
    const others = [
      within(menuCard("Fries")).getByRole("button", { name: "Add to cart" }),
      within(menuCard("Whopper")).getByRole("button", { name: "Decrease Whopper" }),
      ...["Decrease Whopper", "Increase Whopper", "Remove Whopper", "Clear cart"].map((name) =>
        within(tab).getByRole("button", { name }),
      ),
    ];
    for (const button of others) {
      // Not `disabled`: a browser takes the keyboard focus from a button that becomes disabled.
      expect(button).toHaveAttribute("aria-disabled", "true");
      expect(button).toBeEnabled();
      await user.click(button);
    }
    const pay = within(tab).getByRole("button", { name: "Pay $12.78" });
    expect(pay).toBeDisabled();
    await user.click(pay);
    expect(backend.calls.filter((call) => call.method !== "GET")).toHaveLength(1);

    await act(async () => {
      release.resolve(json({}));
      await release.promise;
    });
    expect(await screen.findByRole("button", { name: "Pay $19.17" })).toBeEnabled();
    await user.click(within(menuCard("Whopper")).getByRole("button", { name: "Increase Whopper" }));
    expect(await screen.findByRole("button", { name: "Pay $25.56" })).toBeInTheDocument();
    expect(requestJson(backend.callsTo("POST", "/cart").at(-1))).toMatchObject({
      menu_id: 10,
      expected_cart_version: 1,
    });
  });

  it("keeps the keyboard focus on a dish's button while the first add turns it into the +", async () => {
    installFakeBackend({ user: demoUser });
    const user = renderApp();
    await screen.findByText("Whopper");
    const add = within(menuCard("Whopper")).getByRole("button", { name: "Add to cart" });
    await waitFor(() => expect(add).toBeEnabled());

    act(() => add.focus());
    await user.keyboard("{Enter}");
    expect(await screen.findByRole("button", { name: "Pay $6.39" })).toBeInTheDocument();
    expect(add).toHaveAccessibleName("Increase Whopper");
    expect(add).toHaveFocus();
    await user.keyboard("{Enter}");
    expect(await screen.findByRole("button", { name: "Pay $12.78" })).toBeInTheDocument();
  });

  describe("a double click", () => {
    /** The browser sends the second click to whatever the first one has put under the pointer. */
    async function doubleClick(first: HTMLElement, underThePointer: () => Promise<HTMLElement>) {
      fireEvent.click(first, { detail: 1 });
      fireEvent.click(await underThePointer(), { detail: 2 });
      await flushPromises();
    }
    const cardButton = (name: string) => within(menuCard("Whopper")).findByRole("button", { name });

    it.each(["Decrease Whopper", "Increase Whopper"])(
      "on Add to cart adds one portion when the second click lands on %s",
      async (name) => {
        const backend = installFakeBackend({ user: demoUser });
        renderApp();
        await screen.findByText("Whopper");
        const add = await cardButton("Add to cart");
        await waitFor(() => expect(add).toBeEnabled());

        await doubleClick(add, () => cardButton(name));
        expect(within(menuCard("Whopper")).getByText("1")).toBeInTheDocument();
        expect(backend.calls.filter((call) => call.method !== "GET")).toHaveLength(1);
      },
    );

    it("on - takes two portions away, and does not add the last one again", async () => {
      installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
      renderApp();
      const cartOf = (count: number) => screen.findByRole("button", { name: `Cart (${count})` });

      await cartOf(2);
      await doubleClick(await cardButton("Decrease Whopper"), async () => {
        await cartOf(1);
        return cardButton("Decrease Whopper");
      });
      await cartOf(0);

      fireEvent.click(await cardButton("Add to cart"), { detail: 1 });
      await doubleClick(await cardButton("Decrease Whopper"), () => cardButton("Add to cart"));
      expect(await cartOf(0)).toBeInTheDocument();
    });

    it("on Remove takes one line out when the second click lands on the next line", async () => {
      const friesLine = {
        ...whopperLine,
        order_item_id: 502,
        menu_item_id: 11,
        menu_item_name: "Fries",
      };
      const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine, friesLine] });
      renderApp();

      await doubleClick(await screen.findByRole("button", { name: "Remove Whopper" }), async () => {
        await screen.findByRole("button", { name: "Cart (2)" });
        return screen.getByRole("button", { name: "Remove Fries" });
      });
      expect(screen.getByRole("button", { name: "Remove Fries" })).toBeInTheDocument();
      expect(backend.calls.filter((call) => call.method !== "GET")).toHaveLength(1);
    });

    it("on Add to cart does not confirm the dialog about another restaurant's cart", async () => {
      const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
      const user = renderApp();
      await screen.findByRole("button", { name: "Pay $12.78" });
      await user.click(screen.getByRole("button", { name: /Noodle Nook/ }));
      await screen.findByText("Dan Dan Noodles");

      await doubleClick(screen.getByRole("button", { name: "Add to cart" }), () =>
        screen.findByRole("button", { name: "Clear cart & add" }),
      );
      expect(screen.getByRole("dialog", { name: "Start a new cart?" })).toBeInTheDocument();
      expect(backend.calls.filter((call) => call.method !== "GET")).toHaveLength(1);
    });

    it.each([
      ["Decrease Whopper", "1"],
      ["Increase Whopper", "2"],
    ])("with a third click on %s leaves %s in the cart", async (name, portions) => {
      installFakeBackend({ user: demoUser });
      renderApp();
      await screen.findByText("Whopper");
      const add = await cardButton("Add to cart");
      await waitFor(() => expect(add).toBeEnabled());

      await doubleClick(add, () => cardButton(name));
      fireEvent.click(await cardButton(name), { detail: 3 });
      expect(await within(menuCard("Whopper")).findByText(portions)).toBeInTheDocument();
      await flushPromises();
      expect(within(menuCard("Whopper")).getByText(portions)).toBeInTheDocument();
    });

    it("counts its second click when the first one missed the button", async () => {
      installFakeBackend({ user: demoUser });
      renderApp();
      await screen.findByText("Whopper");
      const add = await cardButton("Add to cart");
      await waitFor(() => expect(add).toBeEnabled());

      await doubleClick(menuCard("Whopper"), () => Promise.resolve(add));
      expect(await cardButton("Increase Whopper")).toBeInTheDocument();
    });

    it.each([
      { apart: 0, payments: 0 },
      // The first click on Pay sent no event: the button was disabled until the answer to the +.
      { apart: 600, payments: 1 },
    ])("on Pay $apart px from a + clicked before pays $payments times", async (row) => {
      const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
      const user = renderApp();
      const pay = await screen.findByRole("button", { name: "Pay $12.78" });
      await fillPaymentForm(user);

      fireEvent.click(await cardButton("Increase Whopper"), { detail: 1, clientX: row.apart });
      expect(pay).toBeDisabled();
      await waitFor(() => expect(pay).toBeEnabled());
      fireEvent.click(pay, { detail: 2 });
      await flushPromises();
      expect(backend.callsTo("POST", "/payments/checkout")).toHaveLength(row.payments);
    });
  });

  it.each([
    { where: "a menu card", method: "POST", path: "/cart" },
    { where: "a cart line", method: "PUT", path: "/cart/items/501" },
  ] as const)(
    "keeps the keyboard focus on the + of $where while it adds, so a second press adds another",
    async ({ where, method, path }) => {
      const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
      const release = deferred();
      backend.on(method, path, async (request) => {
        await release.promise;
        return backend.fetch(request.url, {
          method,
          headers: request.headers,
          body: request.body,
        });
      });
      const user = renderApp();
      await screen.findByRole("button", { name: "Pay $12.78" });
      const place =
        where === "a menu card"
          ? menuCard("Whopper")
          : screen.getByRole("region", { name: "Cart and payment checkout" });
      const more = within(place).getByRole("button", { name: "Increase Whopper" });

      act(() => more.focus());
      await user.keyboard("{Enter}");
      // A browser would take the focus from it if it were disabled now; jsdom does not.
      expect(more).toBeEnabled();
      await user.keyboard("{Enter}");
      expect(backend.callsTo(method, path)).toHaveLength(1);

      await act(async () => {
        release.resolve(json({}));
        await release.promise;
      });
      expect(await screen.findByRole("button", { name: "Pay $19.17" })).toBeInTheDocument();
      expect(more).toHaveFocus();
      await user.keyboard("{Enter}");
      expect(await screen.findByRole("button", { name: "Pay $25.56" })).toBeInTheDocument();

      // Holding the key down is one press, not another portion after every answer.
      expect(fireEvent.keyDown(more, { key: "Enter", repeat: true })).toBe(false);
    },
  );

  it("keeps an add's cart over a read that started before the add", async () => {
    const backend = installFakeBackend({ user: demoUser });
    const user = renderApp();
    await screen.findByRole("button", { name: "Add to cart" });
    const before = json(backend.state.cart);
    const slowRead = deferred();
    backend.on("GET", "/cart", () => slowRead.promise);
    await user.click(screen.getByRole("button", { name: "Admin console" }));
    await user.click(screen.getByRole("button", { name: "Order food" }));
    await waitFor(() => expect(backend.callsTo("GET", "/cart")).toHaveLength(2));

    await user.click(screen.getByRole("button", { name: "Add to cart" }));
    expect(await screen.findByRole("button", { name: "Pay $6.39" })).toBeInTheDocument();
    await act(async () => {
      slowRead.resolve(before);
      await slowRead.promise;
    });
    await flushPromises();
    expect(screen.getByRole("button", { name: "Pay $6.39" })).toBeInTheDocument();
    expect(backend.callsTo("GET", "/cart")).toHaveLength(2);
  });

  it("reads the cart again when an edit's answer is older than the cart shown", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const answer = deferred();
    backend.on("PUT", "/cart/items/501", async (request) => {
      const edited = await backend.fetch(request.url, { method: "PUT", body: request.body });
      await answer.promise;
      return edited;
    });
    const user = renderApp();
    await screen.findByRole("button", { name: "Pay $12.78" });
    const card = menuCard("Whopper");
    await user.click(within(card).getByRole("button", { name: "Decrease Whopper" }));
    await waitFor(() => expect(backend.state.cart.cart_version).toBe(1));

    // Another session adds two, and this tab reads the cart again before the edit answers.
    for (let i = 0; i < 2; i += 1) {
      await backend.fetch("/cart", { method: "POST", body: JSON.stringify({ menu_id: 10 }) });
    }
    await user.click(screen.getByRole("button", { name: "Admin console" }));
    await user.click(screen.getByRole("button", { name: "Order food" }));
    expect(await screen.findByRole("button", { name: "Pay $19.17" })).toBeInTheDocument();
    await act(async () => {
      answer.resolve(json({}));
      await answer.promise;
    });
    await waitFor(() => expect(backend.callsTo("GET", "/cart")).toHaveLength(3));
    expect(backend.callsTo("GET", "/cart").at(-1)?.query.get("latest")).toBe("true");
    expect(await screen.findByRole("button", { name: "Pay $19.17" })).toBeInTheDocument();
  });

  it("retries an add after a lost response with the same key and exactly one new unit", async () => {
    const backend = installFakeBackend({ user: demoUser });
    const user = renderApp();
    backend.on("POST", "/cart", async (request) => {
      await backend.fetch(request.url, {
        method: "POST",
        headers: request.headers,
        body: request.body,
      });
      return apiError(503, "Response lost");
    });
    const add = await screen.findByRole("button", { name: "Add to cart" });
    await user.click(add);
    expect(await screen.findByRole("alert")).toHaveTextContent("Response lost");
    await user.click(add);
    expect(await screen.findByRole("button", { name: "Pay $6.39" })).toBeInTheDocument();
    const keys = idempotencyKeys(backend.callsTo("POST", "/cart"));
    expect(keys[0]).toBeTruthy();
    expect(new Set(keys).size).toBe(1);
    expect(backend.state.cart.cart_version).toBe(1);
    expect(backend.state.cart.order_items[0]?.quantity).toBe(1);
  });

  it.each(["Increase Whopper", "Remove Whopper", "Clear cart"])(
    "refreshes instead of applying a stale %s to another device's new cart",
    async (action) => {
      const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
      const user = renderApp();
      await screen.findByRole("button", { name: "Pay $12.78" });
      const tab = screen.getByRole("region", { name: "Cart and payment checkout" });
      await backend.fetch("/cart", { method: "POST", body: JSON.stringify({ menu_id: 10 }) });
      await user.click(within(tab).getByRole("button", { name: action }));
      expect(await screen.findByRole("button", { name: "Pay $19.17" })).toBeInTheDocument();
      expect(screen.getByRole("alert")).toHaveTextContent("Your cart changed");
      expect(backend.state.cart.order_items[0]?.quantity).toBe(3);
      expect(backend.callsTo("GET", "/cart").at(-1)?.query.get("latest")).toBe("true");
    },
  );

  it("blocks checkout and edits if a different cart has the same version", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();
    const pay = await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);
    backend.state.cart.cart_id = "9007199254740992";
    await user.click(pay);
    expect(await screen.findByRole("button", { name: "Reload page" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /^Pay / })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Clear cart" })).not.toBeInTheDocument();
    expect(backend.state.orders).toHaveLength(0);
    expect(backend.state.cart.order_items).toEqual([whopperLine]);
  });

  it("keeps asking for a page reload when an add answers after the session changed accounts", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const answer = deferred();
    backend.on("POST", "/cart", async (request) => {
      const added = await backend.fetch(request.url, {
        method: "POST",
        headers: request.headers,
        body: request.body,
      });
      await answer.promise;
      return added;
    });
    const user = renderApp();
    await screen.findByRole("button", { name: "Pay $12.78" });
    await user.click(within(menuCard("Whopper")).getByRole("button", { name: "Increase Whopper" }));
    await waitFor(() => expect(backend.state.cart.cart_version).toBe(1));

    // Another tab signs in as someone else, and this tab reads that account's cart.
    backend.state.cart.cart_id = "9007199254740992";
    await user.click(screen.getByRole("button", { name: "Admin console" }));
    await user.click(screen.getByRole("button", { name: "Order food" }));
    expect(await screen.findByRole("button", { name: "Reload page" })).toBeInTheDocument();
    await act(async () => {
      answer.resolve(json({}));
      await answer.promise;
    });
    await waitFor(() => expect(backend.callsTo("GET", "/cart")).toHaveLength(3));
    expect(await screen.findByRole("button", { name: "Reload page" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /^Pay / })).not.toBeInTheDocument();
  });

  it("prices a restaurant's menu, cart and order in the restaurant's currency", async () => {
    installFakeBackend({ user: demoUser });
    const user = renderApp();

    await signedInLabel();
    await user.click(await screen.findByRole("button", { name: /Taco Town/ }));
    expect(await screen.findByText("Fish Taco")).toBeInTheDocument();
    expect(screen.getByText("€0.10")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Add to cart" }));
    const stepper = await screen.findByLabelText("Fish Taco quantity");
    for (const quantity of ["2", "3"]) {
      await user.click(within(stepper).getByRole("button", { name: "Increase Fish Taco" }));
      await waitFor(() => expect(within(stepper).getByText(quantity)).toBeInTheDocument());
    }
    // 3 x 0.10, summed in cents: not 0.30000000000000004.
    const payButton = screen.getByRole("button", { name: "Pay €0.30" });
    expect(screen.getByText("Subtotal €0.30")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "€0.30 total" })).toBeInTheDocument();

    await fillPaymentForm(user);
    await user.click(payButton);
    const confirmation = await screen.findByText("Order confirmation");
    expect(confirmation.closest("article")).toHaveTextContent("3 x Fish Taco · €0.30");
  });

  it("checks out with payment, confirms the order, and refreshes orders and notifications", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();

    const payButton = await screen.findByRole("button", { name: "Pay $12.78" });
    await waitFor(() => expect(backend.callsTo("GET", "/orders")).toHaveLength(1));
    await fillPaymentForm(user);
    expect(screen.getByLabelText("Card number")).toHaveValue("4242 4242 4242 4242");
    await user.click(payButton);

    expect(
      await screen.findByRole("heading", { name: `Order #${orderNoFor(100)}` }),
    ).toBeInTheDocument();
    expect(
      await screen.findByText("Your cart is empty. Checkout is disabled."),
    ).toBeInTheDocument();
    expect(screen.getByLabelText("Card number")).toHaveValue("");

    const checkoutCalls = backend.callsTo("POST", "/payments/checkout");
    expect(idempotencyKeys(checkoutCalls)).toEqual([expect.any(String)]);
    expect(requestJson(checkoutCalls[0])).toEqual({
      expected_cart_id: "9007199254740993",
      expected_cart_version: 0,
      cardholder_name: "Demo User",
      card_number: "4242424242424242",
      expiry: "12/30",
      cvv: "123",
    });
    // The checkout reads the orders again; the order's notification, newer than any
    // before it, reads them once more, but not the after-sales overview: a paid order
    // is not open to a refund request.
    await waitFor(() => {
      expect(backend.callsTo("GET", "/orders")).toHaveLength(3);
      expect(backend.callsTo("GET", "/notifications")).toHaveLength(2);
    });
    await flushPromises();
    expect(backend.callsTo("GET", "/after-sales/cases")).toHaveLength(1);
    expect(await screen.findByRole("button", { name: "Notifications (1)" })).toBeInTheDocument();
  });

  it("confirms an order in a status region that was there, empty, before the payment", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();

    const pay = await screen.findByRole("button", { name: "Pay $12.78" });
    const cartTab = screen.getByRole("region", { name: "Cart and payment checkout" });
    const region = within(cartTab).getByRole("status");
    expect(region).toBeEmptyDOMElement();
    await fillPaymentForm(user);
    const latestCart = deferred();
    backend.on("GET", "/cart", () => latestCart.promise);
    await user.click(pay);

    // The same element through both views of the tab: a new one would not be announced.
    expect(await screen.findByText("Loading the latest cart…")).toBeInTheDocument();
    expect(region).toBeInTheDocument();
    expect(region).toHaveTextContent(`Order #${orderNoFor(100)}`);
    latestCart.resolve(json(backend.state.cart));
    expect(
      await screen.findByText("Your cart is empty. Checkout is disabled."),
    ).toBeInTheDocument();
    expect(region).toBeInTheDocument();
    expect(region).toHaveTextContent(`Order #${orderNoFor(100)}`);
  });

  it("does not call an order paid in its confirmation once it was cancelled", async () => {
    installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();

    const pay = await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);
    await user.click(pay);
    await screen.findByText("Order confirmation");
    await user.click(screen.getByRole("button", { name: "Orders" }));
    await user.click(await screen.findByRole("button", { name: "Cancel order" }));
    expect(await screen.findByText("Cancelled", { selector: ".status-badge" })).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Cart (0)" }));
    const cartTab = screen.getByRole("region", { name: "Cart and payment checkout" });
    expect(cartTab).toHaveTextContent(`Order confirmationOrder #${orderNoFor(100)}`);
    expect(cartTab).not.toHaveTextContent(/\bpaid\b/i);
  });

  it("names the order by its public order number in the confirmation, orders, and notifications", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();

    await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);
    await user.click(screen.getByRole("button", { name: "Pay $12.78" }));
    const orderNo = orderNoFor(100);
    expect(await screen.findByRole("heading", { name: `Order #${orderNo}` })).toBeInTheDocument();

    await user.click(await screen.findByRole("button", { name: "Notifications (1)" }));
    const panel = await screen.findByRole("region", { name: "Order notifications" });
    const card = await within(panel).findByRole("article");
    expect(card).toHaveTextContent(`Order #${orderNo} was paid successfully with 2 item(s).`);
    expect(card).toHaveTextContent(`Order #${orderNo} ·`);

    await user.click(screen.getByRole("button", { name: "Orders" }));
    expect(await screen.findByText(`Order #${orderNo}`)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Status history" }));
    expect(
      await screen.findByRole("region", { name: `Status history of Order #${orderNo}` }),
    ).toBeInTheDocument();
    // The internal id stays in the API paths and never reaches the customer.
    expect(screen.queryByText(/Order #100\b/)).toBeNull();
    expect(backend.callsTo("GET", "/orders/100/history")).toHaveLength(1);
  });

  it("keeps the paid order visible but blocks stale cart actions until a primary read succeeds", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();
    const pay = await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);
    const read = deferred();
    backend.on("GET", "/cart", () => read.promise);
    await user.click(pay);
    expect(await screen.findByText("Loading the latest cart…")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Clear cart" })).not.toBeInTheDocument();

    // Another session has already started a new cart. Never offer to clear it using the old view.
    await backend.fetch("/cart", { method: "POST", body: JSON.stringify({ menu_id: 10 }) });
    await act(async () => {
      read.resolve(apiError(503, "Cart unavailable"));
      await read.promise;
    });
    const reload = await screen.findByRole("button", { name: "Reload cart" });
    expect(screen.getByText("Order confirmation")).toBeInTheDocument();
    expect(screen.getByRole("alert")).toHaveTextContent("Cart unavailable");
    expect(screen.queryByRole("button", { name: /^Pay / })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Clear cart" })).not.toBeInTheDocument();
    expect(within(menuCard("Whopper")).getByRole("button", { name: "Add to cart" })).toBeDisabled();

    await user.click(reload);
    expect(await screen.findByRole("button", { name: "Pay $6.39" })).toBeInTheDocument();
    expect(screen.getByLabelText("Card number")).toHaveValue("");
    expect(backend.callsTo("GET", "/cart").at(-1)?.query.get("latest")).toBe("true");
    expect(backend.callsTo("POST", "/payments/checkout")).toHaveLength(1);
    expect(backend.callsTo("DELETE", "/cart")).toHaveLength(0);
    expect(backend.state.cart.order_items[0]?.quantity).toBe(1);

    // The primary read made the cart actionable again.
    await user.click(within(menuCard("Whopper")).getByRole("button", { name: "Increase Whopper" }));
    expect(await screen.findByRole("button", { name: "Pay $12.78" })).toBeInTheDocument();
  });

  it("ignores late cart reads after CART_CHANGED and only retries payment on reconfirmation", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();
    const pay = await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);
    const before = json(backend.state.cart);
    const slowRead = deferred();
    backend.on("GET", "/cart", () => slowRead.promise);
    await user.click(screen.getByRole("button", { name: "Admin console" }));
    await user.click(screen.getByRole("button", { name: "Order food" }));
    await waitFor(() => expect(backend.callsTo("GET", "/cart")).toHaveLength(2));
    await backend.fetch("/cart", { method: "POST", body: JSON.stringify({ menu_id: 10 }) });
    backend.on("GET", "/cart", () => apiError(503, "Primary unavailable"));
    await user.click(pay);
    const reload = await screen.findByRole("button", { name: "Reload cart" });
    expect(screen.getByText(/Your cart changed/)).toBeInTheDocument();
    expect(backend.callsTo("GET", "/cart")[1]?.signal?.aborted).toBe(true);
    await act(async () => {
      slowRead.resolve(before);
      await slowRead.promise;
    });
    await flushPromises();
    expect(screen.queryByRole("button", { name: /^Pay / })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Clear cart" })).not.toBeInTheDocument();

    await user.click(reload);
    const confirm = await screen.findByRole("button", { name: "Pay $19.17" });
    expect(backend.callsTo("GET", "/cart").at(-1)?.query.get("latest")).toBe("true");
    expect(backend.callsTo("POST", "/payments/checkout")).toHaveLength(1);
    expect(backend.state.orders).toHaveLength(0);
    await user.click(confirm);
    expect(await screen.findByText("Order confirmation")).toBeInTheDocument();
    expect(new Set(idempotencyKeys(backend.callsTo("POST", "/payments/checkout"))).size).toBe(2);
    expect(backend.state.orders[0]?.items[0]?.quantity).toBe(3);
  });

  it("refreshes a changed cart from the primary and waits for a new confirmation", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();
    const pay = await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);
    // Another session adds a third Whopper while this tab still shows two.
    await backend.fetch("/cart", { method: "POST", body: JSON.stringify({ menu_id: 10 }) });
    await user.click(pay);
    expect(await screen.findByRole("alert")).toHaveTextContent("Your cart changed. Review it");
    const confirm = await screen.findByRole("button", { name: "Pay $19.17" });
    expect(backend.callsTo("GET", "/cart").at(-1)?.query.get("latest")).toBe("true");
    expect(backend.state.orders).toHaveLength(0);
    expect(backend.callsTo("POST", "/payments/checkout")).toHaveLength(1);
    await user.click(confirm);
    expect(await screen.findByText("Order confirmation")).toBeInTheDocument();
    const calls = backend.callsTo("POST", "/payments/checkout");
    expect(calls.map(requestJson)).toMatchObject([
      { expected_cart_version: 0 },
      { expected_cart_version: 1 },
    ]);
    expect(new Set(idempotencyKeys(calls)).size).toBe(2);
    expect(backend.state.orders[0]?.items[0]?.quantity).toBe(3);
  });

  it("replays a lost checkout response without hiding the new cart from another session", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();
    const pay = await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);
    backend.on("POST", "/payments/checkout", async (request) => {
      // Commit the first request, then simulate a lost response.
      await backend.fetch(request.url, {
        method: request.method,
        headers: request.headers,
        body: request.body,
      });
      return apiError(503, "Response lost");
    });
    await user.click(pay);
    expect(await screen.findByRole("alert")).toHaveTextContent("Response lost");
    await backend.fetch("/cart", { method: "POST", body: JSON.stringify({ menu_id: 10 }) });
    await user.click(pay);
    expect(await screen.findByText("Order confirmation")).toBeInTheDocument();
    expect(await screen.findByRole("button", { name: "Pay $6.39" })).toBeInTheDocument();
    expect(backend.state.cart.order_items[0]?.quantity).toBe(1);
    expect(backend.state.orders).toHaveLength(1);
    expect(new Set(idempotencyKeys(backend.callsTo("POST", "/payments/checkout"))).size).toBe(1);
    expect(backend.callsTo("DELETE", "/cart")).toHaveLength(0);
  });

  it("shows a checkout error and retries the same payment with the same Idempotency-Key", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    backend.on("POST", "/payments/checkout", () =>
      apiError(503, "Payment gateway timed out", { traceId: "trace-42" }),
    );
    backend.on("POST", "/payments/checkout", () =>
      apiError(503, "Payment gateway timed out", { traceId: "trace-43" }),
    );
    const user = renderApp();

    await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);

    await user.click(screen.getByRole("button", { name: "Pay $12.78" }));
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "503: Payment gateway timed out Trace trace-42.",
    );
    expect(screen.getByRole("button", { name: "Remove Whopper" })).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Pay $12.78" }));
    expect(await screen.findByText(/Trace trace-43/)).toBeInTheDocument();

    // Editing the payment details is a new attempt and must not reuse the old key.
    await user.clear(screen.getByLabelText("CVV"));
    await user.type(screen.getByLabelText("CVV"), "456");
    await user.click(screen.getByRole("button", { name: "Pay $12.78" }));
    expect(
      await screen.findByRole("heading", { name: `Order #${orderNoFor(100)}` }),
    ).toBeInTheDocument();

    const keys = idempotencyKeys(backend.callsTo("POST", "/payments/checkout"));
    expect(keys).toHaveLength(3);
    expect(keys[0]).toEqual(expect.any(String));
    expect(keys[1]).toBe(keys[0]);
    expect(keys[2]).not.toBe(keys[0]);
  });

  it("gives Pay back when a payment gets no answer, and a retry pays only once", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();
    const pay = await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);
    const limit = new AbortController();
    vi.spyOn(AbortSignal, "timeout").mockReturnValueOnce(limit.signal);
    const answer = deferred();
    backend.on("POST", "/payments/checkout", async (request) => {
      // The backend takes the payment, but the connection dies before its answer arrives.
      await backend.fetch(request.url, {
        method: request.method,
        headers: request.headers,
        body: request.body,
      });
      request.signal?.addEventListener("abort", () =>
        answer.reject(new DOMException("signal timed out", "TimeoutError")),
      );
      return answer.promise;
    });
    await user.click(pay);
    await waitFor(() => expect(backend.state.orders).toHaveLength(1));
    expect(pay).toBeDisabled();

    act(() => limit.abort());
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Unable to reach the server. Check the connection and try again.",
    );
    await user.click(pay);
    expect(await screen.findByText("Order confirmation")).toBeInTheDocument();
    expect(backend.state.orders).toHaveLength(1);
    expect(new Set(idempotencyKeys(backend.callsTo("POST", "/payments/checkout"))).size).toBe(1);
  });

  it("shows the backend's message when an item is out of stock and keeps the cart", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    backend.on("POST", "/payments/checkout", () =>
      apiError(
        409,
        "Not enough Whopper left. Lower its quantity or remove it from your cart, then try again.",
        { code: "OUT_OF_STOCK" },
      ),
    );
    const user = renderApp();

    await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);
    await user.click(screen.getByRole("button", { name: "Pay $12.78" }));

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "409: Not enough Whopper left. Lower its quantity or remove it from your cart, then try again.",
    );
    expect(screen.getByRole("button", { name: "Remove Whopper" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Pay $12.78" })).toBeEnabled();
    expect(backend.callsTo("POST", "/payments/checkout")).toHaveLength(1);
  });

  it("reuses the cancel Idempotency-Key when a cancel is retried", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [orderFixture({ id: 7, status: "PAID" })];
    backend.on("POST", "/orders/7/cancel", () => apiError(500, "Database unavailable"));
    const user = renderApp();

    await signedInLabel();
    await user.click(screen.getByRole("button", { name: "Orders" }));
    await user.click(await screen.findByRole("button", { name: "Cancel order" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("500: Database unavailable");

    await user.click(screen.getByRole("button", { name: "Cancel order" }));
    expect(await screen.findByText("Cancelled", { selector: ".status-badge" })).toBeInTheDocument();

    const keys = idempotencyKeys(backend.callsTo("POST", "/orders/7/cancel"));
    expect(keys).toHaveLength(2);
    expect(keys[0]).toEqual(expect.any(String));
    expect(keys[1]).toBe(keys[0]);
  });
});

describe("rate-limited requests", () => {
  it("shows a refused add on the menu card the customer used, with any tab open", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.on("POST", "/cart", () => rateLimited(1, "trace-rl"));
    const user = renderApp();

    await signedInLabel();
    // The Cart tab is not shown while the customer adds from the menu.
    await user.click(screen.getByRole("button", { name: "Orders" }));
    await user.click(await screen.findByRole("button", { name: "Add to cart" }));

    const card = menuCard("Whopper");
    expect(await within(card).findByRole("alert")).toHaveTextContent(
      "429: Too many requests. Try again in 1 second. Trace trace-rl.",
    );
    // The Cart tab does not repeat it.
    await user.click(screen.getByRole("button", { name: "Cart (0)" }));
    expect(screen.getAllByRole("alert")).toHaveLength(1);

    // Once the bucket refilled the same add goes through and the error is gone.
    await user.click(within(card).getByRole("button", { name: "Add to cart" }));
    const stepper = await within(card).findByLabelText("Whopper quantity");
    expect(within(stepper).getByText("1")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(backend.callsTo("POST", "/cart").map(requestJson)).toMatchObject([
      { menu_id: 10 },
      { menu_id: 10 },
    ]);
  });

  it("reports a cart change where it was asked for: the menu card or the Cart tab", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    backend.on("PUT", "/cart/items/501", () => rateLimited(1, "trace-card"));
    backend.on("PUT", "/cart/items/501", () =>
      apiError(503, "Cart unavailable", { traceId: "trace-tab" }),
    );
    const user = renderApp();

    await screen.findByRole("button", { name: "Pay $12.78" });
    const card = menuCard("Whopper");
    await user.click(within(card).getByRole("button", { name: "Decrease Whopper" }));
    expect(await within(card).findByRole("alert")).toHaveTextContent(
      "429: Too many requests. Try again in 1 second. Trace trace-card.",
    );
    const cartTab = screen.getByRole("region", { name: "Cart and payment checkout" });
    expect(within(cartTab).queryByRole("alert")).not.toBeInTheDocument();

    await user.click(within(cartTab).getByRole("button", { name: "Increase Whopper" }));
    expect(await within(cartTab).findByRole("alert")).toHaveTextContent(
      "503: Cart unavailable Trace trace-tab.",
    );
    expect(screen.getAllByRole("alert")).toHaveLength(2);
    expect(backend.state.cart.order_items).toEqual([whopperLine]);

    // A change that goes through shows its cart and drops both messages.
    await user.click(within(cartTab).getByRole("button", { name: "Increase Whopper" }));
    expect(await screen.findByRole("button", { name: "Pay $19.17" })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("says when to retry a refused checkout and retries it with the same Idempotency-Key", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    backend.on("POST", "/payments/checkout", () => rateLimited(6, "trace-rl"));
    const user = renderApp();

    await screen.findByRole("button", { name: "Pay $12.78" });
    await fillPaymentForm(user);
    await user.click(screen.getByRole("button", { name: "Pay $12.78" }));
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "429: Too many requests. Try again in 6 seconds. Trace trace-rl.",
    );

    await user.click(screen.getByRole("button", { name: "Pay $12.78" }));
    expect(
      await screen.findByRole("heading", { name: `Order #${orderNoFor(100)}` }),
    ).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();

    const keys = idempotencyKeys(backend.callsTo("POST", "/payments/checkout"));
    expect(keys).toHaveLength(2);
    expect(keys[0]).toEqual(expect.any(String));
    expect(keys[1]).toBe(keys[0]);
  });
});

describe("menu card errors", () => {
  const cartTab = () => screen.getByRole("region", { name: "Cart and payment checkout" });
  const menu = () => screen.getByRole("region", { name: "Restaurant and menu browsing" });

  it.each([
    {
      command: "Decrease Whopper",
      method: "PUT",
      path: "/cart/items/501",
      pay: "Pay $6.39",
      left: 1,
    },
    { command: "Increase Whopper", method: "POST", path: "/cart", pay: "Pay $19.17", left: 3 },
  ] as const)(
    "shows a failed re-read after a late answer to $command on that card until a later read succeeds",
    async ({ command, method, path, pay, left }) => {
      const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
      const answer = deferred();
      backend.on(method, path, async (request) => {
        const done = await backend.fetch(request.url, {
          method,
          headers: request.headers,
          body: request.body,
        });
        await answer.promise;
        return done;
      });
      const user = renderApp();

      await screen.findByRole("button", { name: "Pay $12.78" });
      const card = menuCard("Whopper");
      await user.click(within(card).getByRole("button", { name: command }));
      await waitFor(() => expect(backend.state.cart.cart_version).toBe(1));
      // A workspace switch reads the changed cart before the command answers.
      await user.click(screen.getByRole("button", { name: "Admin console" }));
      await user.click(screen.getByRole("button", { name: "Order food" }));
      expect(await screen.findByRole("button", { name: pay })).toBeInTheDocument();
      backend.on("GET", "/cart", () =>
        apiError(503, "Cart unavailable", { traceId: "trace-read" }),
      );
      await act(async () => {
        answer.resolve(json({}));
        await answer.promise;
      });

      // The command went through; only the read after its late answer failed, and the card says so.
      expect(await within(card).findByRole("alert")).toHaveTextContent(
        "503: Cart unavailable Trace trace-read.",
      );
      expect(
        within(cartTab()).queryByRole("button", { name: "Clear cart" }),
      ).not.toBeInTheDocument();

      // The cart is unavailable for editing until a read succeeds.
      await user.click(within(cartTab()).getByRole("button", { name: "Reload cart" }));
      expect(await screen.findByRole("button", { name: pay })).toBeInTheDocument();
      expect(backend.state.cart.order_items[0]?.quantity).toBe(left);
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    },
  );

  it("shows a failed cart read above the menu while another tab hides the Cart tab", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.on("GET", "/cart", () => apiError(503, "Cart unavailable"));
    const user = renderApp();

    // The Cart tab shows it itself, next to the button that helps.
    await screen.findByRole("button", { name: "Reload cart" });
    expect(within(cartTab()).getByRole("alert")).toHaveTextContent("503: Cart unavailable");
    expect(within(menu()).queryByRole("alert")).toBeNull();

    await user.click(screen.getByRole("button", { name: "Orders" }));
    expect(within(menu()).getByRole("alert")).toHaveTextContent("503: Cart unavailable");
    expect(await screen.findByRole("button", { name: "Add to cart" })).toBeDisabled();
  });

  it.each([
    {
      change: "the cart changed on another device",
      cartId: "9007199254740993",
      message: "409: Your cart changed. Review it before trying again.",
    },
    {
      change: "another tab signed in to another account",
      cartId: "9007199254740992",
      message: "Your shopping session changed. Reload the page to continue.",
    },
  ])("says above the menu that $change, with the Cart tab closed", async ({ cartId, message }) => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();

    await screen.findByRole("button", { name: "Pay $12.78" });
    await user.click(screen.getByRole("button", { name: "Orders" }));
    await backend.fetch("/cart", { method: "POST", body: JSON.stringify({ menu_id: 10 }) });
    backend.state.cart.cart_id = cartId;
    await user.click(within(menuCard("Whopper")).getByRole("button", { name: "Increase Whopper" }));
    expect(await within(menu()).findByRole("alert")).toHaveTextContent(message);

    await user.click(screen.getByRole("button", { name: /^Cart/ }));
    expect(within(cartTab()).getByRole("alert")).toHaveTextContent(message);
    expect(within(menu()).queryByRole("alert")).toBeNull();
  });

  it("drops a refused add once another card's add changed the cart", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.on("POST", "/cart", () => rateLimited(1, "trace-rl"));
    const user = renderApp();

    await user.click(await screen.findByRole("button", { name: "Add to cart" }));
    expect(await within(menuCard("Whopper")).findByRole("alert")).toHaveTextContent(
      "429: Too many requests. Try again in 1 second. Trace trace-rl.",
    );

    await user.click(screen.getByRole("button", { name: /Noodle Nook/ }));
    await screen.findByText("Dan Dan Noodles");
    await user.click(
      within(menuCard("Dan Dan Noodles")).getByRole("button", { name: "Add to cart" }),
    );
    expect(await screen.findByRole("button", { name: "Pay $11.00" })).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /Burger Barn/ }));
    await screen.findByText("Whopper");
    expect(within(menuCard("Whopper")).queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("keeps a card's error through a read that was already running, and drops it on Clear cart", async () => {
    const backend = installFakeBackend({ user: demoUser });
    const read = deferred();
    const user = renderApp();

    await user.click(await screen.findByRole("button", { name: "Add to cart" }));
    await screen.findByRole("button", { name: "Pay $6.39" });
    backend.on("GET", "/cart", () => read.promise);
    await user.click(screen.getByRole("button", { name: "Admin console" }));
    await user.click(screen.getByRole("button", { name: "Order food" }));
    await waitFor(() => expect(backend.callsTo("GET", "/cart")).toHaveLength(2));

    // Another card's add is refused while the workspace re-read is still running.
    backend.on("POST", "/cart", () => rateLimited(1, "trace-noodles"));
    await user.click(screen.getByRole("button", { name: /Noodle Nook/ }));
    await screen.findByText("Dan Dan Noodles");
    const noodles = menuCard("Dan Dan Noodles");
    await user.click(within(noodles).getByRole("button", { name: "Add to cart" }));
    expect(await within(noodles).findByRole("alert")).toHaveTextContent(
      "429: Too many requests. Try again in 1 second. Trace trace-noodles.",
    );

    await act(async () => {
      read.resolve(json(backend.state.cart));
      await read.promise;
    });
    expect(await screen.findByRole("button", { name: "Pay $6.39" })).toBeInTheDocument();
    expect(within(noodles).getByRole("alert")).toHaveTextContent("Try again in 1 second.");

    await user.click(within(cartTab()).getByRole("button", { name: "Clear cart" }));
    expect(
      await screen.findByText("Your cart is empty. Checkout is disabled."),
    ).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("drops a card's error when checkout empties the cart", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    backend.on("PUT", "/cart/items/501", () => rateLimited(1, "trace-rl"));
    const user = renderApp();

    await screen.findByRole("button", { name: "Pay $12.78" });
    const card = menuCard("Whopper");
    await user.click(within(card).getByRole("button", { name: "Decrease Whopper" }));
    expect(await within(card).findByRole("alert")).toHaveTextContent("Try again in 1 second.");

    await fillPaymentForm(user);
    await user.click(screen.getByRole("button", { name: "Pay $12.78" }));
    expect(
      await screen.findByRole("heading", { name: `Order #${orderNoFor(100)}` }),
    ).toBeInTheDocument();
    expect(within(card).queryByRole("alert")).not.toBeInTheDocument();
    expect(backend.callsTo("GET", "/cart")).toHaveLength(2);
  });
});

describe("after-sales", () => {
  const whopperItem: OrderItem = {
    id: 5,
    menu_item_id: 10,
    restaurant_id: 1,
    price: 6.39,
    currency: USD,
    quantity: 2,
    menu_item_name: "Whopper",
    menu_item_description: null,
    menu_item_image_url: null,
  };
  const completedOrder = orderFixture({
    id: 7,
    status: "COMPLETED",
    total_price: 12.78,
    items: [whopperItem],
  });
  const refundRequest = () =>
    screen.findByRole("region", { name: `Refund request for Order #${orderNoFor(7)}` });
  /** A notification the backend wrote for order `orderId`. */
  const notice = (id: number, eventType: string, title: string, message: string, orderId = 7) => ({
    id,
    order_id: orderId,
    order_no: orderNoFor(orderId),
    event_type: eventType,
    title,
    message: `Order #${orderNoFor(orderId)} ${message}`,
    created_at: "2026-10-16T12:00:00",
  });

  const openOrders = async (user: UserEvent) => {
    await signedInLabel();
    await user.click(screen.getByRole("button", { name: "Orders" }));
  };

  /** Opens the order's request form and fills it for one cold Whopper. */
  const fillRequest = async (user: UserEvent, button = "Request a refund") => {
    await user.click(await screen.findByRole("button", { name: button }));
    await user.click(screen.getByLabelText("Selected items"));
    await user.click(screen.getByRole("button", { name: "More Whopper" }));
    await user.selectOptions(screen.getByLabelText("Reason"), "QUALITY_ISSUE");
    await user.type(screen.getByLabelText("What went wrong?"), "Cold");
  };

  afterEach(() => {
    vi.useRealTimers();
  });

  it("retries a failed request with its Idempotency-Key and a changed one with a new key", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    backend.on("POST", "/orders/7/after-sales", () =>
      apiError(503, "After-sales unavailable", { traceId: "trace-81" }),
    );
    backend.on("POST", "/orders/7/after-sales", () =>
      apiError(503, "After-sales unavailable", { traceId: "trace-82" }),
    );
    const user = renderApp();

    await openOrders(user);
    await fillRequest(user);
    expect(
      screen.getByRole("form", { name: `Refund request for Order #${orderNoFor(7)}` }),
    ).toHaveTextContent("Refund amount $6.39");
    await user.click(screen.getByRole("button", { name: "Submit request" }));
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "503: After-sales unavailable Trace trace-81.",
    );

    // The same request again is a retry of the same attempt.
    await user.click(screen.getByRole("button", { name: "Submit request" }));
    expect(await screen.findByText(/Trace trace-82/)).toBeInTheDocument();

    // Asking for both Whoppers is another request.
    await user.click(screen.getByRole("button", { name: "More Whopper" }));
    await user.click(screen.getByRole("button", { name: "Submit request" }));
    const request = await refundRequest();
    expect(within(request).getByText("Waiting for the restaurant")).toBeInTheDocument();
    expect(within(request).getByText(/^Restaurant answers in/)).toBeInTheDocument();
    expect(within(request).getByText("2 x Whopper · $12.78")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Request a refund" })).toBeNull();

    const calls = backend.callsTo("POST", "/orders/7/after-sales");
    expect(calls.map((call) => requestJson(call))).toEqual([
      {
        scope: "ITEMS",
        lines: [{ order_item_id: 5, quantity: 1 }],
        reason_code: "QUALITY_ISSUE",
        description: "Cold",
      },
      {
        scope: "ITEMS",
        lines: [{ order_item_id: 5, quantity: 1 }],
        reason_code: "QUALITY_ISSUE",
        description: "Cold",
      },
      {
        scope: "ITEMS",
        lines: [{ order_item_id: 5, quantity: 2 }],
        reason_code: "QUALITY_ISSUE",
        description: "Cold",
      },
    ]);
    const keys = idempotencyKeys(calls);
    expect(keys[0]).toEqual(expect.any(String));
    expect(keys[1]).toBe(keys[0]);
    expect(keys[2]).toEqual(expect.any(String));
    expect(keys[2]).not.toBe(keys[0]);
  });

  it("keeps a half-written request through a look at another tab", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    const user = renderApp();

    await openOrders(user);
    await fillRequest(user);
    const form = { name: `Refund request for Order #${orderNoFor(7)}` };
    await user.click(screen.getByRole("button", { name: "Notifications (0)" }));
    expect(screen.queryByRole("form", form)).toBeNull();

    await user.click(screen.getByRole("button", { name: "Orders" }));
    const request = within(screen.getByRole("form", form));
    expect(request.getByRole("group", { name: "Whopper refund quantity" })).toHaveTextContent("1");
    expect(request.getByLabelText("Reason")).toHaveValue("QUALITY_ISSUE");
    expect(request.getByLabelText("What went wrong?")).toHaveValue("Cold");
  });

  it("retries a failed withdrawal with its key, then requests once more with a new key", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    backend.on("POST", /^\/after-sales\/cases\/\d+\/withdraw$/, () =>
      apiError(500, "Database unavailable"),
    );
    const user = renderApp();

    await openOrders(user);
    await fillRequest(user);
    await user.click(screen.getByRole("button", { name: "Submit request" }));
    const request = await refundRequest();

    await user.click(within(request).getByRole("button", { name: "Withdraw request" }));
    const dialog = screen.getByRole("dialog", { name: "Withdraw this refund request?" });
    await user.click(within(dialog).getByRole("button", { name: "Withdraw" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("500: Database unavailable");
    await user.click(within(dialog).getByRole("button", { name: "Withdraw" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
    expect(within(request).getByText("Closed: Withdrawn")).toBeInTheDocument();

    // The same draft again is the order's second (and last) request, not a retry.
    await fillRequest(user, "Request a refund again (1 left)");
    await user.click(screen.getByRole("button", { name: "Submit request" }));
    expect(
      await screen.findByRole("heading", { name: "Second refund request" }),
    ).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Request a refund/ })).toBeNull();

    const withdrawKeys = idempotencyKeys(
      backend.calls.filter((call) => call.method === "POST" && call.path.endsWith("/withdraw")),
    );
    expect(withdrawKeys).toHaveLength(2);
    expect(withdrawKeys[1]).toBe(withdrawKeys[0]);
    const openCalls = backend.callsTo("POST", "/orders/7/after-sales");
    expect(requestJson(openCalls[1])).toEqual(requestJson(openCalls[0]));
    const openKeys = idempotencyKeys(openCalls);
    expect(openKeys[1]).toEqual(expect.any(String));
    expect(openKeys[1]).not.toBe(openKeys[0]);
    expect(backend.state.afterSalesCases.map((item) => item.attempt_no)).toEqual([2, 1]);
  });

  it("offers no other request once a rejected request is withdrawn", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    backend.state.afterSalesCases = [
      afterSalesCaseFixture({
        id: 900,
        order_id: 7,
        status: "REJECTED",
        merchant_decision: "REJECTED",
        merchant_note: "Looked fine when it left",
        deadline_at: backendTimestamp(48 * 60 * 60 * 1000),
      }),
    ];
    const user = renderApp();

    await openOrders(user);
    const request = await refundRequest();
    expect(screen.queryByRole("button", { name: /Request a refund/ })).toBeNull();
    await user.click(within(request).getByRole("button", { name: "Withdraw request" }));
    const dialog = screen.getByRole("dialog", { name: "Withdraw this refund request?" });
    expect(dialog).toHaveTextContent(
      "After a rejection, withdrawing ends this order's refund requests: it cannot get another one.",
    );
    const reads = backend.callsTo("GET", "/after-sales/cases").length;
    await user.click(within(dialog).getByRole("button", { name: "Withdraw" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
    expect(within(request).getByText("Closed: Withdrawn")).toBeInTheDocument();

    // The overview read after the withdrawal does not list the order: no request again.
    await waitFor(() =>
      expect(backend.callsTo("GET", "/after-sales/cases").length).toBeGreaterThan(reads),
    );
    await flushPromises();
    expect(screen.queryByRole("button", { name: /Request a refund/ })).toBeNull();
    expect(backend.state.afterSalesCases[0]?.history.at(-1)).toMatchObject({
      action: "CUSTOMER_WITHDRAW",
      from_status: "REJECTED",
    });
  });

  it("reads the overview again after the read that was running when Refresh was clicked", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    const offered = afterSalesCaseFixture({
      id: 900,
      order_id: 7,
      status: "COUNTER_OFFERED",
      offered_amount: 3,
      merchant_decision: "OFFERED",
    });
    backend.state.afterSalesCases = [offered];
    const slowFirstRead = deferred();
    backend.on("GET", "/after-sales/cases", () => slowFirstRead.promise);
    const user = renderApp();

    await openOrders(user);
    await user.click(screen.getByRole("button", { name: "Refresh" }));
    await flushPromises();
    // Refresh lets the read in flight finish and owes one more read after it.
    expect(backend.callsTo("GET", "/after-sales/cases")).toHaveLength(1);
    expect(backend.callsTo("GET", "/after-sales/cases")[0]?.signal?.aborted).toBe(false);

    // The first read, from before the offer, answers; the owed read brings the offer.
    await act(async () => {
      slowFirstRead.resolve(
        json({ cases: [{ ...offered, status: "PENDING_MERCHANT", offered_amount: null }] }),
      );
      await slowFirstRead.promise;
    });
    const request = await refundRequest();
    expect(await within(request).findByText("Partial refund offered")).toBeInTheDocument();
    expect(within(request).getByRole("button", { name: "Accept $3.00" })).toBeInTheDocument();
    expect(backend.callsTo("GET", "/after-sales/cases")).toHaveLength(2);
  });

  // usePolling arms its interval in an effect, which can run a task after the render a waitFor
  // saw, so advancing the fake clock at once could find no interval. Three are armed then: the
  // notifications poll, the case's countdown clock (useNow) and the overview poll. vi.waitFor
  // polls on real timers; Testing Library's waitFor would add a fake interval of its own.
  const overviewPollingArmed = () => vi.waitFor(() => expect(vi.getTimerCount()).toBe(3));

  it("polls a refund in progress and stops once it is refunded", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    backend.state.afterSalesCases = [
      afterSalesCaseFixture({
        id: 900,
        order_id: 7,
        status: "REFUNDING",
        approved_amount: 6.39,
        merchant_decision: "APPROVED",
        resolution: "MERCHANT_APPROVED",
        deadline_at: null,
        refund: refundFixture({ id: 901, case_id: 900, order_id: 7 }),
      }),
    ];
    const overviewReads = () => backend.callsTo("GET", "/after-sales/cases").length;
    render(<App />);

    await signedInLabel();
    fireEvent.click(screen.getByRole("button", { name: "Orders" }));
    const request = await refundRequest();
    expect(within(request).getByText("Refund of $6.39: Pending")).toBeInTheDocument();
    expect(overviewReads()).toBe(1);

    await overviewPollingArmed();
    act(() => {
      vi.advanceTimersByTime(AFTER_SALES_POLL_MS);
    });
    await waitFor(() => expect(overviewReads()).toBe(2));

    settleAfterSalesRefund(backend.state, 900);
    act(() => {
      vi.advanceTimersByTime(AFTER_SALES_POLL_MS);
    });
    await waitFor(() =>
      expect(within(request).getByText("Refund of $6.39: Refunded")).toBeInTheDocument(),
    );
    expect(
      within(request).getByText("Refunded", { selector: ".status-badge" }),
    ).toBeInTheDocument();
    expect(overviewReads()).toBe(3);

    // Everything is final: no more reads.
    act(() => {
      vi.advanceTimersByTime(AFTER_SALES_POLL_MS * 3);
    });
    await flushPromises();
    expect(overviewReads()).toBe(3);
  });

  it("stops polling a refund that failed, says support will call, and reads it again on Refresh", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    const approved = afterSalesCaseFixture({
      id: 900,
      order_id: 7,
      status: "REFUNDING",
      approved_amount: 6.39,
      merchant_decision: "APPROVED",
      resolution: "MERCHANT_APPROVED",
      deadline_at: null,
      refund: refundFixture({ id: 901, case_id: 900, order_id: 7 }),
    });
    backend.state.afterSalesCases = [approved];
    const overviewReads = () => backend.callsTo("GET", "/after-sales/cases").length;
    render(<App />);

    await signedInLabel();
    fireEvent.click(screen.getByRole("button", { name: "Orders" }));
    const request = await refundRequest();
    expect(within(request).getByText("Refund of $6.39: Pending")).toBeInTheDocument();
    const notice = within(request).getByRole("status");
    expect(notice).toBeEmptyDOMElement();

    // The executor gives up: the case stays REFUNDING until an admin retries the refund.
    const { refund } = approved;
    if (!refund) {
      throw new Error("missing fixture");
    }
    Object.assign(refund, {
      status: "FAILED",
      attempts: 5,
      last_error: "Gateway timeout",
      next_attempt_at: null,
    });
    await overviewPollingArmed();
    act(() => {
      vi.advanceTimersByTime(AFTER_SALES_POLL_MS);
    });
    await waitFor(() =>
      expect(within(request).getByText("Refund of $6.39: Failed")).toBeInTheDocument(),
    );
    expect(
      within(request).getByText("Refund failed", { selector: ".status-badge" }),
    ).toBeInTheDocument();
    // In the live region that was in the page before it, so screen readers announce it.
    expect(within(request).getByRole("status")).toBe(notice);
    expect(notice).toHaveTextContent(
      "The refund did not go through. Our support team will contact you about it.",
    );
    // The reason is for the platform only.
    expect(within(request).queryByText(/Gateway timeout/)).toBeNull();
    expect(overviewReads()).toBe(2);

    // Nothing moves it on its own: no more reads.
    act(() => {
      vi.advanceTimersByTime(AFTER_SALES_POLL_MS * 3);
    });
    await flushPromises();
    expect(overviewReads()).toBe(2);

    // An admin retried the refund: the customer's Refresh shows it, and polling resumes.
    Object.assign(refund, { status: "PENDING", last_error: null });
    fireEvent.click(screen.getByRole("button", { name: "Refresh" }));
    await waitFor(() =>
      expect(within(request).getByText("Refund of $6.39: Pending")).toBeInTheDocument(),
    );
    expect(notice).toBeEmptyDOMElement();
    expect(overviewReads()).toBe(3);
    await overviewPollingArmed();
    act(() => {
      vi.advanceTimersByTime(AFTER_SALES_POLL_MS);
    });
    await waitFor(() => expect(overviewReads()).toBe(4));
  });

  it("offers a refund once a polled notification says the order completed", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [{ ...completedOrder, status: "ACCEPTED" }];
    backend.state.notifications = [
      notice(40, "order.accepted", "Order accepted", "was accepted by the restaurant."),
    ];
    const orderReads = () => backend.callsTo("GET", "/orders").length;
    const overviewReads = () => backend.callsTo("GET", "/after-sales/cases").length;
    const notificationReads = () => backend.callsTo("GET", "/notifications").length;
    render(<App />);

    await signedInLabel();
    fireEvent.click(screen.getByRole("button", { name: "Orders" }));
    expect(await screen.findByText("Accepted", { selector: ".status-badge" })).toBeInTheDocument();
    await waitFor(() => expect(notificationReads()).toBe(1));
    await flushPromises();
    expect([orderReads(), overviewReads()]).toEqual([1, 1]);

    // The order moves on, but a preparing order is not open to a request: no overview read.
    backend.state.orders = [{ ...completedOrder, status: "PREPARING" }];
    backend.state.notifications.unshift(
      notice(41, "order.preparing", "Preparing your order", "is now being prepared."),
    );
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });
    expect(await screen.findByText("Preparing", { selector: ".status-badge" })).toBeInTheDocument();
    await flushPromises();
    expect(screen.queryByRole("button", { name: "Request a refund" })).toBeNull();
    expect([orderReads(), overviewReads()]).toEqual([2, 1]);

    // What the backend does on completion: the order turns COMPLETED, then the
    // notification consumer writes the order.completed notice. The delivery's notice
    // came a moment before it, so the poll brings both.
    backend.state.orders = [completedOrder];
    backend.state.notifications.unshift(
      notice(43, "order.completed", "Order completed", "is completed."),
      notice(42, "delivery.delivered", "Order delivered", "was delivered. Enjoy your meal!"),
    );
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });

    expect(await screen.findByRole("button", { name: "Request a refund" })).toBeInTheDocument();
    expect(screen.getByText("Completed", { selector: ".status-badge" })).toBeInTheDocument();
    expect([orderReads(), overviewReads()]).toEqual([3, 2]);

    // Polls that bring nothing newer read nothing else.
    for (const reads of [4, 5]) {
      act(() => {
        vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
      });
      await waitFor(() => expect(notificationReads()).toBe(reads));
      await flushPromises();
    }
    expect([orderReads(), overviewReads()]).toEqual([3, 2]);
  });

  it("offers a refund when the order completed before any notification read answered", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [{ ...completedOrder, status: "PREPARING" }];
    backend.on("GET", "/notifications", () => apiError(503, "Database busy"));
    render(<App />);

    await signedInLabel();
    fireEvent.click(screen.getByRole("button", { name: "Orders" }));
    expect(await screen.findByText("Preparing", { selector: ".status-badge" })).toBeInTheDocument();
    await waitFor(() => expect(backend.callsTo("GET", "/notifications")).toHaveLength(1));
    await flushPromises();

    backend.state.orders = [completedOrder];
    backend.state.notifications = [
      notice(42, "order.completed", "Order completed", "is completed."),
    ];
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });
    expect(await screen.findByRole("button", { name: "Request a refund" })).toBeInTheDocument();
  });

  it("offers a refund when the completion's notice commits after a later one was read", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [{ ...completedOrder, status: "PREPARING" }];
    backend.state.notifications = [
      notice(41, "order.preparing", "Preparing your order", "is now being prepared."),
    ];
    render(<App />);

    await signedInLabel();
    fireEvent.click(screen.getByRole("button", { name: "Orders" }));
    expect(await screen.findByText("Preparing", { selector: ".status-badge" })).toBeInTheDocument();
    await waitFor(() => expect(backend.callsTo("GET", "/notifications")).toHaveLength(1));
    await flushPromises();

    // The order completed. Its notice took id 42, but the delivery's notice (43), written
    // by another consumer, committed first: this poll brings 43 only.
    backend.state.orders = [completedOrder];
    backend.state.notifications.unshift(
      notice(43, "delivery.delivered", "Order delivered", "was delivered. Enjoy your meal!"),
    );
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });
    expect(await screen.findByText("Completed", { selector: ".status-badge" })).toBeInTheDocument();

    // Then 42 commits, below 43 by its time.
    backend.state.notifications.splice(
      1,
      0,
      notice(42, "order.completed", "Order completed", "is completed."),
    );
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });
    expect(await screen.findByRole("button", { name: "Request a refund" })).toBeInTheDocument();
  });

  it("reads the refund requests again on an after-sales notification", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [completedOrder];
    // The executor gave up on the refund, so the overview does not poll it.
    backend.state.afterSalesCases = [
      afterSalesCaseFixture({
        id: 900,
        order_id: 7,
        status: "REFUNDING",
        approved_amount: 6.39,
        merchant_decision: "APPROVED",
        resolution: "MERCHANT_APPROVED",
        deadline_at: null,
        refund: refundFixture({
          id: 901,
          case_id: 900,
          order_id: 7,
          status: "FAILED",
          attempts: 5,
          next_attempt_at: null,
        }),
      }),
    ];
    backend.state.notifications = [
      notice(40, "aftersales.refund_approved", "Refund approved", "gets a refund of $6.39."),
    ];
    const orderReads = () => backend.callsTo("GET", "/orders").length;
    const overviewReads = () => backend.callsTo("GET", "/after-sales/cases").length;
    render(<App />);

    await signedInLabel();
    fireEvent.click(screen.getByRole("button", { name: "Orders" }));
    const request = await refundRequest();
    expect(within(request).getByText("Refund of $6.39: Failed")).toBeInTheDocument();
    await waitFor(() => expect(backend.callsTo("GET", "/notifications")).toHaveLength(1));
    await flushPromises();
    expect([orderReads(), overviewReads()]).toEqual([1, 1]);

    // An admin retried the refund, it went through, and the customer is told.
    settleAfterSalesRefund(backend.state, 900);
    backend.state.notifications.unshift(
      notice(41, "aftersales.case_refunded", "Refund completed", "was refunded $6.39."),
    );
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });

    await waitFor(() =>
      expect(within(request).getByText("Refund of $6.39: Refunded")).toBeInTheDocument(),
    );
    expect([orderReads(), overviewReads()]).toEqual([2, 2]);
  });

  it("shows the automatic refund of an order cancelled elsewhere once it is notified", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [orderFixture({ id: 7, status: "PAID", total_price: 9 })];
    backend.state.notifications = [
      notice(40, "order.paid", "Payment confirmed", "was paid successfully with 1 item(s)."),
    ];
    render(<App />);

    await signedInLabel();
    fireEvent.click(screen.getByRole("button", { name: "Orders" }));
    expect(await screen.findByText("Paid", { selector: ".status-badge" })).toBeInTheDocument();
    await waitFor(() => expect(backend.callsTo("GET", "/notifications")).toHaveLength(1));

    // Cancelled by someone else (the fake's admin route opens the refund like the
    // backend), then the notification consumer writes the order.cancelled notice.
    await backend.fetch("/orders/7/status", {
      method: "PATCH",
      body: JSON.stringify({ status: "CANCELLED" }),
    });
    backend.state.notifications.unshift(
      notice(41, "order.cancelled", "Order cancelled", "was cancelled by the platform."),
    );
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });

    expect(await screen.findByText("Automatic refund $9.00: Refunding")).toBeInTheDocument();
    expect(screen.getByText("Cancelled", { selector: ".status-badge" })).toBeInTheDocument();
    expect(backend.callsTo("GET", "/after-sales/cases")).toHaveLength(2);
  });

  it("reads the refund requests again after a page of only new notifications", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    /** `count` notifications of other orders, ids from `firstId` up, newest first. */
    const otherOrders = (firstId: number, count: number) =>
      Array.from({ length: count }, (_, index) => {
        const id = firstId + count - 1 - index;
        return notice(id, "order.paid", "Payment confirmed", "was paid.", 1000 + id);
      });
    backend.state.orders = [{ ...completedOrder, status: "PREPARING" }];
    backend.state.notifications = otherOrders(1, NOTIFICATION_LIMIT);
    const orderReads = () => backend.callsTo("GET", "/orders").length;
    const overviewReads = () => backend.callsTo("GET", "/after-sales/cases").length;
    const notificationReads = () => backend.callsTo("GET", "/notifications").length;
    render(<App />);

    await signedInLabel();
    fireEvent.click(screen.getByRole("button", { name: "Orders" }));
    expect(await screen.findByText("Preparing", { selector: ".status-badge" })).toBeInTheDocument();
    await waitFor(() => expect(notificationReads()).toBe(1));
    await flushPromises();
    expect([orderReads(), overviewReads()]).toEqual([1, 1]);

    // Every read is a full page now; one new notification on it hides nothing.
    backend.state.notifications.unshift(
      notice(51, "delivery.assigned", "Rider assigned", "has a rider."),
    );
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });
    await waitFor(() => expect(notificationReads()).toBe(2));
    await flushPromises();
    expect([orderReads(), overviewReads()]).toEqual([2, 1]);

    // More new notifications than a page holds: the completion lies beyond the page.
    backend.state.orders = [completedOrder];
    backend.state.notifications.unshift(
      ...otherOrders(53, NOTIFICATION_LIMIT),
      notice(52, "order.completed", "Order completed", "is completed."),
    );
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });

    expect(await screen.findByRole("button", { name: "Request a refund" })).toBeInTheDocument();
    expect([orderReads(), overviewReads()]).toEqual([3, 2]);
  });

  it("keeps a cancel's result over an order read a notification started before it", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    const paidOrder = orderFixture({ id: 7, status: "PAID" });
    // A copy: the fake's cancel changes the order in its state.
    backend.state.orders = [{ ...paidOrder }];
    backend.state.notifications = [
      notice(40, "order.paid", "Payment confirmed", "was paid successfully with 1 item(s)."),
    ];
    render(<App />);

    await signedInLabel();
    fireEvent.click(screen.getByRole("button", { name: "Orders" }));
    expect(await screen.findByText("Paid", { selector: ".status-badge" })).toBeInTheDocument();
    await waitFor(() => expect(backend.callsTo("GET", "/notifications")).toHaveLength(1));

    // A new notification starts an order read, which answers only after the cancel.
    const slowRead = deferred();
    backend.on("GET", "/orders", () => slowRead.promise);
    backend.state.notifications.unshift(
      notice(41, "order.accepted", "Order accepted", "was accepted by the restaurant."),
    );
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });
    await waitFor(() => expect(backend.callsTo("GET", "/orders")).toHaveLength(2));

    fireEvent.click(screen.getByRole("button", { name: "Cancel order" }));
    expect(await screen.findByText("Cancelled", { selector: ".status-badge" })).toBeInTheDocument();

    // The read from before the cancel carries the PAID order: it must not come back.
    await act(async () => {
      slowRead.resolve(json([paidOrder]));
      await slowRead.promise;
    });
    await flushPromises();
    expect(screen.getByText("Cancelled", { selector: ".status-badge" })).toBeInTheDocument();
    expect(screen.queryByText("Paid", { selector: ".status-badge" })).toBeNull();
  });

  it("shows the automatic refund of a paid order the customer cancelled", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [orderFixture({ id: 7, status: "PAID", total_price: 9 })];
    const user = renderApp();

    await openOrders(user);
    await user.click(await screen.findByRole("button", { name: "Cancel order" }));

    expect(await screen.findByText("Automatic refund $9.00: Refunding")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Request a refund/ })).toBeNull();
    expect(backend.callsTo("GET", "/after-sales/cases").length).toBeGreaterThanOrEqual(2);
  });

  it("refunds only half of an order the customer cancelled after the rider picked it up", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [orderFixture({ id: 7, status: "ACCEPTED", total_price: 9.01 })];
    backend.state.orderPickups.set(7, "2026-10-21T09:30:00");
    const user = renderApp();

    await openOrders(user);
    await user.click(await screen.findByRole("button", { name: "Cancel order" }));

    // 50% of $9.01, rounded half-even like the backend: $4.50.
    expect(await screen.findByText("Automatic refund $4.50: Refunding")).toBeInTheDocument();
  });

  it("shows that the automatic refund of a cancelled order failed", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [orderFixture({ id: 7, status: "PAID", total_price: 9 })];
    const user = renderApp();

    await openOrders(user);
    await user.click(await screen.findByRole("button", { name: "Cancel order" }));
    expect(await screen.findByText("Automatic refund $9.00: Refunding")).toBeInTheDocument();
    expect(screen.queryByText(/Our support team will contact you/)).toBeNull();

    // The executor gives up on the refund the cancel opened.
    const refund = backend.state.afterSalesCases.find((item) => item.order_id === 7)?.refund;
    if (!refund) {
      throw new Error("the cancel opened no refund");
    }
    Object.assign(refund, { status: "FAILED", attempts: 5, last_error: "Card account closed" });
    await user.click(screen.getByRole("button", { name: "Refresh" }));

    expect(await screen.findByText("Automatic refund $9.00: Refund failed")).toBeInTheDocument();
    expect(
      screen.getByText(
        "The refund did not go through. Our support team will contact you about it.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText(/Card account closed/)).toBeNull();
  });
});

describe("admin console order tools", () => {
  it("reuses the status-change Idempotency-Key on retry and starts a new one for a new change", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.state.orders = [orderFixture({ id: 7, status: "PAID" })];
    backend.on("PATCH", "/orders/7/status", () =>
      apiError(503, "Order service unavailable", { traceId: "trace-51" }),
    );
    backend.on("PATCH", "/orders/7/status", () =>
      apiError(503, "Order service unavailable", { traceId: "trace-52" }),
    );
    const user = renderApp();

    await signedInLabel();
    await user.click(screen.getByRole("button", { name: "Admin console" }));
    // The console is a lazy chunk: its tabs appear once it has loaded.
    await user.click(await screen.findByRole("button", { name: "Order tools" }));
    await user.type(screen.getByLabelText("Order ID"), "7");
    expect(screen.getByLabelText("Target status")).toHaveValue("ACCEPTED");

    await user.click(screen.getByRole("button", { name: "Update status" }));
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "503: Order service unavailable Trace trace-51.",
    );

    // Submitting the same order and status again is a retry of the same transition.
    await user.click(screen.getByRole("button", { name: "Update status" }));
    expect(await screen.findByText(/Trace trace-52/)).toBeInTheDocument();

    // A different target status is a new transition, not a retry.
    await user.selectOptions(screen.getByLabelText("Target status"), "PREPARING");
    await user.click(screen.getByRole("button", { name: "Update status" }));
    expect(
      await screen.findByText(`Order #${orderNoFor(7)} (id 7) is PREPARING`),
    ).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();

    // That one succeeded, so the same status again is a new command, not its retry.
    await user.click(screen.getByRole("button", { name: "Update status" }));
    await waitFor(() => expect(backend.callsTo("PATCH", "/orders/7/status")).toHaveLength(4));

    const calls = backend.callsTo("PATCH", "/orders/7/status");
    expect(calls.map(requestJson)).toEqual([
      { status: "ACCEPTED" },
      { status: "ACCEPTED" },
      { status: "PREPARING" },
      { status: "PREPARING" },
    ]);
    const keys = idempotencyKeys(calls);
    expect(keys[0]).toEqual(expect.any(String));
    expect(keys[1]).toBe(keys[0]);
    expect(keys[2]).toEqual(expect.any(String));
    expect(keys[2]).not.toBe(keys[0]);
    expect(keys[3]).toEqual(expect.any(String));
    expect(keys[3]).not.toBe(keys[2]);
  });
});

describe("session expiry", () => {
  it("returns to the logged-out state when a protected request comes back 401", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const user = renderApp();

    await signedInLabel();
    await screen.findByRole("button", { name: "Pay $12.78" });

    // The server-side session disappears (timeout, restart, logout elsewhere).
    backend.state.user = null;
    const menuStepper = screen.getByLabelText("Whopper quantity");
    await user.click(within(menuStepper).getByRole("button", { name: "Increase Whopper" }));

    expect(await screen.findByRole("alert")).toHaveTextContent(SESSION_EXPIRED_MESSAGE);
    expect(screen.getByText("Session expired")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Logout" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Sign in" })).toBeInTheDocument();
    expect(screen.getByText("Sign in to load and edit your cart.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Cart (0)" })).toBeInTheDocument();

    // Signing in again restores the cart from the server.
    await user.type(screen.getByLabelText("Email"), demoUser.email);
    await user.type(screen.getByLabelText("Password"), "demo123");
    await user.click(screen.getByRole("button", { name: "Sign in" }));
    expect(await screen.findByRole("button", { name: "Pay $12.78" })).toBeInTheDocument();
    expect(screen.queryByText(SESSION_EXPIRED_MESSAGE)).not.toBeInTheDocument();
  });
});

describe("menu loading", () => {
  it("never lets a stale menu response overwrite the restaurant selected after it", async () => {
    const backend = installFakeBackend();
    const noodleMenu = deferred();
    const tacoMenu = deferred();
    backend.on("GET", "/restaurant/2/menu", () => noodleMenu.promise);
    backend.on("GET", "/restaurant/3/menu", () => tacoMenu.promise);
    const user = renderApp();

    expect(await screen.findByText("Whopper")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /Noodle Nook/ }));
    expect(screen.getByText("Loading menu...")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /Taco Town/ }));

    await act(async () => {
      tacoMenu.resolve(json(menusFixture[3]));
      await tacoMenu.promise;
    });
    expect(await screen.findByText("Fish Taco")).toBeInTheDocument();

    // The slower response for the restaurant the user already left arrives last.
    await act(async () => {
      noodleMenu.resolve(json(menusFixture[2]));
      await noodleMenu.promise;
    });
    await flushPromises();

    expect(screen.getByText("Fish Taco")).toBeInTheDocument();
    expect(screen.queryByText("Dan Dan Noodles")).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Taco Town" })).toBeInTheDocument();
    expect(backend.callsTo("GET", "/restaurants")).toHaveLength(1);
    expect(backend.callsTo("GET", "/restaurant/2/menu")).toHaveLength(1);
    expect(backend.callsTo("GET", "/restaurant/3/menu")).toHaveLength(1);
    expect(backend.callsTo("GET", "/restaurant/2/menu")[0]?.signal?.aborted).toBe(true);
    expect(backend.callsTo("GET", "/restaurant/3/menu")[0]?.signal?.aborted).toBe(false);
  });

  it("shows a clear error when the backend answers with an unexpected shape", async () => {
    const backend = installFakeBackend();
    backend.on("GET", "/restaurant/1/menu", () => json([{ id: 10, name: "Whopper" }]));
    renderApp();

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Unexpected response from the server: menu[0].restaurant_id should be a number, got undefined.",
    );
  });

  it("reads the restaurants again on Try again, and never calls a failed read an empty list", async () => {
    const backend = installFakeBackend();
    backend.on("GET", "/restaurants", () => apiError(503, "Catalog unavailable"));
    const user = renderApp();

    expect(await screen.findByRole("alert")).toHaveTextContent("503: Catalog unavailable");
    expect(screen.queryByText("No restaurants are available right now.")).not.toBeInTheDocument();
    expect(screen.queryByText("No menu items are listed.")).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText("Whopper")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(backend.callsTo("GET", "/restaurants")).toHaveLength(2);
  });

  it("reads the menu again on Try again", async () => {
    const backend = installFakeBackend();
    backend.on("GET", "/restaurant/1/menu", () => apiError(503, "Menu unavailable"));
    const user = renderApp();

    expect(await screen.findByRole("alert")).toHaveTextContent("503: Menu unavailable");
    expect(screen.queryByText("No menu items are listed.")).not.toBeInTheDocument();
    expect(screen.queryByText("0 dishes")).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText("Whopper")).toBeInTheDocument();
    expect(screen.getByText("1 dish")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(backend.callsTo("GET", "/restaurant/1/menu")).toHaveLength(2);
    expect(backend.callsTo("GET", "/restaurants")).toHaveLength(1);
  });
});

describe("notification polling", () => {
  afterEach(() => {
    resetVisibility();
    vi.useRealTimers();
  });

  it("polls every 15 seconds, pauses while the tab is hidden, and catches up when it is shown", async () => {
    // Fake only the interval so Testing Library's own timeouts keep working.
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    const notificationCalls = () => backend.callsTo("GET", "/notifications").length;
    render(<App />);

    await signedInLabel();
    await waitFor(() => expect(notificationCalls()).toBe(1));

    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });
    await waitFor(() => expect(notificationCalls()).toBe(2));

    setVisibility("hidden");
    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS * 4);
    });
    await flushPromises();
    expect(notificationCalls()).toBe(2);

    setVisibility("visible");
    await waitFor(() => expect(notificationCalls()).toBe(3));

    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS);
    });
    await waitFor(() => expect(notificationCalls()).toBe(4));
  });

  it("stops polling when the user turns it off, and reads at once when it is on again", async () => {
    vi.useFakeTimers({ toFake: ["setInterval", "clearInterval"] });
    const backend = installFakeBackend({ user: demoUser });
    const notificationCalls = () => backend.callsTo("GET", "/notifications").length;
    render(<App />);

    await signedInLabel();
    fireEvent.click(screen.getByRole("button", { name: "Notifications (0)" }));
    fireEvent.click(screen.getByLabelText("Auto-refresh"));
    await waitFor(() => expect(notificationCalls()).toBe(1));

    act(() => {
      vi.advanceTimersByTime(NOTIFICATION_POLL_MS * 3);
    });
    await flushPromises();
    expect(notificationCalls()).toBe(1);

    fireEvent.click(screen.getByLabelText("Auto-refresh"));
    await waitFor(() => expect(notificationCalls()).toBe(2));
  });
});

describe.each([
  {
    tab: "Orders",
    path: "/orders",
    loadingText: "Loading orders...",
    emptyText: "No orders have been placed yet.",
  },
  {
    tab: "Notifications (0)",
    path: "/notifications",
    loadingText: "Loading notifications...",
    emptyText: "No notifications yet. An update can take a moment to arrive.",
  },
])("the first read of $path", ({ tab, path, loadingText, emptyText }) => {
  it("shows its error without saying the list is empty", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.on("GET", path, () => apiError(503, "Database busy"));
    const user = renderApp();

    await signedInLabel();
    await user.click(screen.getByRole("button", { name: tab }));
    expect(await screen.findByRole("alert")).toHaveTextContent("503: Database busy");
    expect(screen.queryByText(emptyText)).toBeNull();
    expect(screen.queryByText(loadingText)).toBeNull();
  });

  it("shows a loading row until it answers, and the empty list after", async () => {
    const backend = installFakeBackend({ user: demoUser });
    const firstRead = deferred();
    backend.on("GET", path, () => firstRead.promise);
    const user = renderApp();

    await signedInLabel();
    await user.click(screen.getByRole("button", { name: tab }));
    expect(screen.getByText(loadingText)).toBeInTheDocument();
    expect(screen.queryByText(emptyText)).toBeNull();

    await act(async () => {
      firstRead.resolve(json([]));
      await firstRead.promise;
    });
    expect(await screen.findByText(emptyText)).toBeInTheDocument();
    expect(screen.queryByText(loadingText)).toBeNull();
  });
});
