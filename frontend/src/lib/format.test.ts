import { describe, expect, it } from "vitest";
import { ApiError } from "../api/client";
import { LEGACY_CURRENCY, currencyCode, isCurrencyCode } from "../api/currency";
import {
  EMPTY_CART,
  errorCopy,
  formatDateTime,
  formatMoney,
  lineTotal,
  minorDigits,
  parseTimestamp,
  timeLeft,
  utcTimestamp,
} from "./format";
import { amountInputExample, amountInputRule, isPartialAmount, parseAmountInput } from "./forms";

describe("formatMoney", () => {
  it("writes an amount with its currency's symbol and decimals", () => {
    expect(formatMoney(12.78, currencyCode("USD"))).toBe("$12.78");
    expect(formatMoney(11, currencyCode("USD"))).toBe("$11.00");
    expect(formatMoney(0.5, currencyCode("EUR"))).toBe("€0.50");
    expect(formatMoney(4.5, currencyCode("GBP"))).toBe("£4.50");
    // The yen has no minor unit.
    expect(formatMoney(950, currencyCode("JPY"))).toBe("¥950");
    expect(formatMoney(1234567.5, currencyCode("USD"))).toBe("$1,234,567.50");
    expect(formatMoney(0, LEGACY_CURRENCY)).toBe("$0.00");
  });

  it("shows an empty cart in the legacy currency until it holds an item", () => {
    expect(formatMoney(EMPTY_CART.total_price, EMPTY_CART.currency)).toBe("$0.00");
  });
});

describe("lineTotal", () => {
  it("multiplies in integer hundredths, not in floating point", () => {
    expect(0.1 * 3).not.toBe(0.3);
    expect(lineTotal(0.1, 3)).toBe(0.3);
    expect(lineTotal(6.39, 2)).toBe(12.78);
    expect(lineTotal(1.15, 3)).toBe(3.45);
    expect(lineTotal(4.89, 0)).toBe(0);
    expect(formatMoney(lineTotal(0.1, 3), currencyCode("EUR"))).toBe("€0.30");
  });
});

describe("currency codes", () => {
  it("are three upper-case letters", () => {
    expect(isCurrencyCode("USD")).toBe(true);
    expect(isCurrencyCode("usd")).toBe(false);
    expect(isCurrencyCode("US")).toBe(false);
    expect(isCurrencyCode(840)).toBe(false);
    expect(() => currencyCode("EURO")).toThrow(RangeError);
  });
});

describe("backend timestamps", () => {
  const noonUtc = Date.UTC(2026, 9, 20, 12);

  it("are tested in a zone behind UTC, where reading them as local time is hours off", () => {
    // vite.config.ts sets TZ for the tests; in UTC itself local and UTC parsing would agree.
    expect(Intl.DateTimeFormat().resolvedOptions().timeZone).toBe("America/New_York");
    expect(new Date(noonUtc).getTimezoneOffset()).toBe(4 * 60);
    expect(Date.parse("2026-10-20T12:00:00")).toBe(noonUtc + 4 * 60 * 60 * 1000);
  });

  it("are read as UTC when they carry no offset, the way the backend writes them", () => {
    expect(parseTimestamp("2026-10-20T12:00:00")).toBe(noonUtc);
    // Java leaves out zero seconds and writes up to nine decimals; a Date keeps milliseconds.
    expect(parseTimestamp("2026-10-20T12:00")).toBe(noonUtc);
    expect(parseTimestamp("2026-10-20T12:00:00.250")).toBe(noonUtc + 250);
    expect(parseTimestamp("2026-10-20T12:00:00.123456")).toBe(noonUtc + 123);
    expect(utcTimestamp("2026-10-20T12:00:00.123456")).toBe("2026-10-20T12:00:00.123456Z");
  });

  it("keep an explicit Z or offset, and stay invalid when they do not parse", () => {
    expect(utcTimestamp("2026-10-20T12:00:00Z")).toBe("2026-10-20T12:00:00Z");
    expect(parseTimestamp("2026-10-20T12:00:00Z")).toBe(noonUtc);
    expect(utcTimestamp("2026-10-20T14:00:00+02:00")).toBe("2026-10-20T14:00:00+02:00");
    expect(parseTimestamp("2026-10-20T14:00:00+02:00")).toBe(noonUtc);
    expect(parseTimestamp("2026-10-20T08:00:00-04:00")).toBe(noonUtc);
    ["", "soon", "2026-10-20T25:00:00", "2026-13-01T12:00:00", "20261020T120000"].forEach((value) =>
      expect(parseTimestamp(value)).toBeNaN(),
    );
    expect(utcTimestamp("soon")).toBe("soon");
  });

  it("are shown in the browser's zone, and as they came when they do not parse", () => {
    expect(formatDateTime("2026-10-20T12:00:00")).toBe(new Date(noonUtc).toLocaleString());
    expect(formatDateTime("2026-10-20T12:00:00")).toBe(
      new Date(noonUtc).toLocaleString(undefined, { timeZone: "America/New_York" }),
    );
    expect(formatDateTime("soon")).toBe("soon");
    expect(formatDateTime(null)).toBe("Pending timestamp");
  });
});

describe("timeLeft", () => {
  const now = Date.UTC(2026, 9, 20, 12);

  it("counts down to a backend LocalDateTime (UTC) with the two largest units", () => {
    expect(timeLeft("2026-10-21T16:30:00", now)).toBe("1d 4h");
    expect(timeLeft("2026-10-20T15:12:59", now)).toBe("3h 12m");
    expect(timeLeft("2026-10-20T12:02:05", now)).toBe("2m 05s");
    expect(timeLeft("2026-10-20T12:00:40", now)).toBe("40s");
  });

  it("is null once the deadline passed or when it does not parse", () => {
    expect(timeLeft("2026-10-20T12:00:00", now)).toBeNull();
    expect(timeLeft("2026-10-19T12:00:00", now)).toBeNull();
    expect(timeLeft("soon", now)).toBeNull();
  });
});

describe("amount inputs", () => {
  const usd = currencyCode("USD");
  const jpy = currencyCode("JPY");

  it("accept digits with at most two decimals", () => {
    expect(parseAmountInput(" 4.5 ", usd)).toBe(4.5);
    expect(parseAmountInput("4.50", usd)).toBe(4.5);
    expect(parseAmountInput("12", usd)).toBe(12);
    ["", "4.567", "-1", "1e2", ".5", "abc"].forEach((input) =>
      expect(parseAmountInput(input, usd)).toBeNull(),
    );
  });

  it("take a comma before the last one or two digits as the decimal point", () => {
    // The decimal keypad of a phone set to a comma region has no ".".
    expect(parseAmountInput("4,50", usd)).toBe(4.5);
    expect(parseAmountInput(" 4,5 ", usd)).toBe(4.5);
    // Three digits after a comma are a thousands group, and only one separator is taken.
    ["1,000", "4,567", "1,000.50", "1,2,3", "4,5.0", ",5", "4,"].forEach((input) =>
      expect(parseAmountInput(input, usd)).toBeNull(),
    );
  });

  it("accept only whole amounts in a currency without minor unit", () => {
    expect(minorDigits(jpy)).toBe(0);
    expect(minorDigits(currencyCode("KRW"))).toBe(0);
    expect(minorDigits(currencyCode("EUR"))).toBe(2);
    expect(parseAmountInput(" 450 ", jpy)).toBe(450);
    ["4.50", "4.5", "4,50", "4.", "1,000", "", "abc"].forEach((input) =>
      expect(parseAmountInput(input, jpy)).toBeNull(),
    );
    expect(amountInputRule(jpy)).toBe("as a whole number");
    expect(amountInputExample(jpy)).toBe("5");
    expect(amountInputRule(usd)).toBe("with at most two decimals");
    expect(amountInputExample(usd)).toBe("4.50");
  });

  it("compare a partial amount with the total in hundredths", () => {
    expect(isPartialAmount(0.1 + 0.2, 0.31)).toBe(true);
    expect(isPartialAmount(6.39, 6.39)).toBe(false);
    expect(isPartialAmount(0, 6.39)).toBe(false);
    expect(isPartialAmount(6.38, 6.39)).toBe(true);
  });
});

describe("errorCopy", () => {
  it("writes an API error's status, message and trace id", () => {
    expect(
      errorCopy(
        new ApiError("Payment gateway timed out", { status: 503, traceId: "trace-42" }),
        "Unable to pay.",
      ),
    ).toBe("503: Payment gateway timed out Trace trace-42.");
    expect(errorCopy(new ApiError("", { status: 500 }), "Unable to pay.")).toBe(
      "500: Unable to pay.",
    );
    expect(errorCopy(new TypeError("Failed to fetch"), "Unable to pay.")).toBe("Failed to fetch");
    expect(errorCopy("boom", "Unable to pay.")).toBe("Unable to pay.");
  });

  it("tells a rate-limited user when to try again, from the Retry-After seconds", () => {
    const refused = (retryAfter: number | null, traceId?: string) =>
      new ApiError("Too many requests", {
        status: 429,
        code: "RATE_LIMITED",
        retryAfter,
        traceId,
      });

    expect(errorCopy(refused(3, "trace-rl"), "Unable to add item.")).toBe(
      "429: Too many requests. Try again in 3 seconds. Trace trace-rl.",
    );
    expect(errorCopy(refused(1), "Unable to add item.")).toBe(
      "429: Too many requests. Try again in 1 second.",
    );
    expect(errorCopy(refused(12), "Unable to add item.")).toBe(
      "429: Too many requests. Try again in 12 seconds.",
    );
    // Without a (usable) Retry-After: the status message.
    expect(errorCopy(refused(null, "trace-rl"), "Unable to add item.")).toBe(
      "429: Too many requests. Wait a moment and try again. Trace trace-rl.",
    );
    // The code alone is enough, and the status alone (a 429 from a proxy).
    expect(errorCopy(new ApiError("Slow down", { code: "RATE_LIMITED", retryAfter: 2 }), "x")).toBe(
      "Too many requests. Try again in 2 seconds.",
    );
    expect(errorCopy(new ApiError("<html>", { status: 429 }), "x")).toBe(
      "429: Too many requests. Wait a moment and try again.",
    );
  });

  it("explains temporary stock contention and keeps the trace for support", () => {
    const busy = new ApiError("Retry with the same key", {
      status: 503,
      code: "STOCK_BUSY",
      traceId: "stock-1",
    });
    expect(errorCopy(busy, "Unable to pay.")).toBe(
      "503: This item is in high demand. Wait a moment and try checkout again. Trace stock-1.",
    );
  });

  it("keeps the backend's message for other statuses, even with a Retry-After", () => {
    expect(
      errorCopy(new ApiError("Maintenance", { status: 503, retryAfter: 30 }), "Unable to pay."),
    ).toBe("503: Maintenance");
  });
});
