import { describe, expect, it } from "vitest";
import { orderReasonCopy } from "./labels";

describe("orderReasonCopy", () => {
  it.each([
    ["CUSTOMER_CANCELLED", "Cancelled by the customer"],
    [
      "MERCHANT_REJECTED: Out of buns: back at 5",
      "Rejected by the restaurant: Out of buns: back at 5",
    ],
    // A code this frontend does not know, and text an admin typed.
    ["STORM: closed early", "STORM: closed early"],
    ["Duplicate order", "Duplicate order"],
  ])("says %s in words", (reason, copy) => {
    expect(orderReasonCopy(reason)).toBe(copy);
  });
});
