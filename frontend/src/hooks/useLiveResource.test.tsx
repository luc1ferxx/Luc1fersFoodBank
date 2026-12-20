import { act, renderHook } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { ApiError } from "../api/client";
import { type Deferred, deferred } from "../test/fakeHttp";
import { STALE_READ_MS, useLiveResource } from "./useLiveResource";

/** A fetcher whose reads stay open until the test answers them. */
const heldReads = () => {
  const reads: { key: string; signal: AbortSignal; answer: Deferred<string> }[] = [];
  const fetcher = (key: string, signal: AbortSignal) => {
    const answer = deferred<string>();
    reads.push({ key, signal, answer });
    return answer.promise;
  };
  const states = () => reads.map(({ key, signal }) => `${key}${signal.aborted ? " aborted" : ""}`);
  return { reads, fetcher, states };
};

describe("useLiveResource", () => {
  it("owes one read for the reloads during a read, and starts it when that read fails", async () => {
    const { reads, fetcher, states } = heldReads();
    const { result } = renderHook(() => useLiveResource("all", fetcher, "Unable to load."));

    act(() => {
      result.current.reload();
      result.current.reload();
    });
    expect(states()).toEqual(["all"]);

    await act(async () => {
      reads[0]?.answer.reject(new ApiError("Database busy", { status: 503 }));
      await Promise.resolve();
    });
    expect(result.current.error).toBe("503: Database busy");
    expect(reads).toHaveLength(2);
    expect(result.current.loading).toBe(true);

    await act(async () => {
      reads[1]?.answer.resolve("fresh");
      await Promise.resolve();
    });
    expect(result.current).toMatchObject({ data: "fresh", error: "", loading: false });
    expect(reads).toHaveLength(2);
  });

  it("drops the read in flight, and what a reload owed, on a key change or a command result", async () => {
    const { reads, fetcher, states } = heldReads();
    const { result, rerender } = renderHook(
      ({ key }) => useLiveResource(key, fetcher, "Unable to load."),
      { initialProps: { key: "ALL" } },
    );

    act(() => result.current.reload());
    rerender({ key: "PAID" });
    expect(states()).toEqual(["ALL aborted", "PAID"]);

    act(() => result.current.reload());
    act(() => result.current.applyAndReload((data) => data));
    expect(states()).toEqual(["ALL aborted", "PAID aborted", "PAID"]);

    // The newest read started after both reloads: nothing more is owed.
    await act(async () => {
      reads[2]?.answer.resolve("paid");
      await Promise.resolve();
    });
    expect(result.current).toMatchObject({ data: "paid", loading: false });
    expect(states()).toEqual(["ALL aborted", "PAID aborted", "PAID"]);
  });

  it("aborts a read that has run for STALE_READ_MS at the next reload instead of waiting for it", () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    try {
      const { fetcher, states } = heldReads();
      const { result } = renderHook(() => useLiveResource("all", fetcher, "Unable to load."));

      act(() => {
        vi.advanceTimersByTime(STALE_READ_MS - 1);
      });
      act(() => result.current.reload());
      expect(states()).toEqual(["all"]);

      // A hung connection: the read never settles, so the next reload replaces it.
      act(() => {
        vi.advanceTimersByTime(1);
      });
      act(() => result.current.reload());
      expect(states()).toEqual(["all aborted", "all"]);
    } finally {
      vi.useRealTimers();
    }
  });
});
