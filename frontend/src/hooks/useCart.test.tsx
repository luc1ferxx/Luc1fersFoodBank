import { act, renderHook, waitFor } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import type { CartItem, MenuItem } from "../api/dto";
import { USD, apiError, deferred, demoUser, installFakeBackend } from "../test/fakeBackend";
import { useCart } from "./useCart";

const whopper: MenuItem = {
  id: 10,
  restaurant_id: 1,
  name: "Whopper",
  description: "Flame grilled burger",
  price: 6.39,
  currency: USD,
  image_url: "",
};
const noodles: MenuItem = { ...whopper, id: 20, restaurant_id: 2, name: "Dan Dan Noodles" };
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

describe("useCart", () => {
  it("starts no command while another runs, even from callbacks of an earlier render", async () => {
    const backend = installFakeBackend({ user: demoUser, cartItems: [whopperLine] });
    const writes = () => backend.calls.filter((call) => call.method !== "GET").length;
    const { result } = renderHook(() => useCart(demoUser, () => undefined));
    await waitFor(() => expect(result.current.cart.order_items).toHaveLength(1));
    const beforeConflict = result.current;
    await act(() => result.current.addItem(noodles));
    expect(result.current.conflict?.item).toBe(noodles);

    const stale = result.current;
    const replace = deferred();
    backend.on("POST", "/cart", () => replace.promise);
    act(() => void stale.resolveConflict());
    expect(result.current.busy).toBe(true);
    expect(writes()).toBe(2);

    await act(() =>
      Promise.all([
        beforeConflict.addItem(whopper),
        stale.resolveConflict(),
        stale.decreaseItem(whopper.id),
        stale.setLineQuantity(whopperLine, 5),
        stale.removeAll(),
      ]),
    );
    expect(writes()).toBe(2);

    // A failed command lets the next one start.
    await act(async () => {
      replace.resolve(apiError(503, "Cart unavailable"));
      await replace.promise;
    });
    expect(result.current.busy).toBe(false);
    await act(() => result.current.resolveConflict());
    expect(writes()).toBe(3);
    expect(result.current.cart.order_items.map((line) => line.menu_item_name)).toEqual([
      "Dan Dan Noodles",
    ]);
  });
});
