import { act, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { sessionReducer } from "./hooks/useSession";
import {
  apiError,
  deferred,
  demoUser,
  installFakeBackend,
  json,
  merchantUser,
} from "./test/fakeBackend";
import { renderApp } from "./test/helpers";

const SIGN_OUT_FAILED = "Sign-out failed: your session may still be active. Try again.";

/** The header's Logout, the one every workspace shows. */
const headerLogout = () =>
  within(screen.getByRole("banner")).getByRole("button", { name: "Logout" });

describe("signing out", () => {
  it("keeps the user signed in until POST /logout succeeds", async () => {
    const backend = installFakeBackend({ user: demoUser });
    backend.on("POST", "/logout", () =>
      apiError(503, "Service temporarily unavailable, please retry", {
        code: "SERVICE_UNAVAILABLE",
        traceId: "trace-51",
      }),
    );
    backend.on("POST", "/logout", () => Promise.reject(new TypeError("Failed to fetch")));
    const user = renderApp();
    const signedIn = `${demoUser.first_name} is signed in`;

    await screen.findByText(signedIn);
    await user.click(headerLogout());
    expect(await screen.findByRole("alert")).toHaveTextContent(
      `503: ${SIGN_OUT_FAILED} Trace trace-51.`,
    );
    expect(screen.getByText(signedIn)).toBeInTheDocument();
    expect(screen.queryByText("Signed out.")).toBeNull();

    // This one never reached the server.
    await user.click(headerLogout());
    expect(await screen.findByText(SIGN_OUT_FAILED)).toBeInTheDocument();
    expect(screen.getByText(signedIn)).toBeInTheDocument();
    expect(screen.queryByText("Signed out.")).toBeNull();

    await user.click(headerLogout());
    expect(await screen.findByText("Signed out.")).toBeInTheDocument();
    expect(screen.getByText("Guest browsing")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).toBeNull();
    expect(backend.callsTo("POST", "/logout")).toHaveLength(3);
  });

  it("leaves out of the header an error the page showed before /me restored the session", async () => {
    const backend = installFakeBackend({ user: demoUser });
    const me = deferred();
    backend.on("GET", "/me", () => me.promise);
    const user = renderApp();

    // The public menu shows before /me answers, so a click can still ask the "guest" to sign in.
    const [add] = await screen.findAllByRole("button", { name: /sign in to add/i });
    if (!add) {
      throw new Error("no menu item to add");
    }
    await user.click(add);
    await act(async () => {
      me.resolve(json(demoUser));
      await me.promise;
    });

    await screen.findByText(`${demoUser.first_name} is signed in`);
    expect(within(screen.getByRole("banner")).queryByRole("alert")).toBeNull();
  });

  it("ignores a guest's sign-in prompt that arrives after /me restored the session", () => {
    // A click React handles with the guest's handler just before it renders the restored user.
    const restored = sessionReducer(
      { user: null, status: "loading", mode: "login", pending: false, message: "", error: "" },
      { type: "restored", user: demoUser },
    );
    const prompt = "Sign in to add menu items to your cart.";

    expect(sessionReducer(restored, { type: "sessionRequired", error: prompt })).toBe(restored);
  });

  it("shows a failed sign-out on a console too", async () => {
    const backend = installFakeBackend({ user: merchantUser });
    backend.on("POST", "/logout", () => apiError(503, "Service temporarily unavailable"));
    const user = renderApp();

    await screen.findByRole("heading", { name: "Burger Barn orders" });
    await user.click(headerLogout());
    expect(await screen.findByRole("alert")).toHaveTextContent(`503: ${SIGN_OUT_FAILED}`);
    expect(screen.getByRole("region", { name: "Merchant console" })).toBeInTheDocument();
  });
});
