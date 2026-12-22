# Luc1fer's Food Bank frontend

React 19 single-page app in strict TypeScript, built with [Vite](https://vite.dev). The Spring Boot backend in `../backend` serves the production build and the JSON API.

Requires Node `^22.22.2 || ^24.15.0 || >=26.0.0` (the range the locked Vitest, jsdom, ESLint, and Vite all support); CI and the Docker build use Node 24 LTS.

## Scripts

| Command             | What it does                                                                                                                                                                                                                                                                                                                                       |
| ------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `npm ci`            | Install the locked dependencies (no `--legacy-peer-deps` needed).                                                                                                                                                                                                                                                                                  |
| `npm start`         | Vite dev server on http://localhost:3000. API paths from `src/api/proxyPaths.ts` are proxied to http://localhost:8080; set `DEV_PROXY_TARGET` to use another backend.                                                                                                                                                                              |
| `npm run typecheck` | `tsc --noEmit` for `tsconfig.app.json` (everything in `src/`, tests included) and `tsconfig.node.json` (`vite.config.ts`, `scripts/*.js` through JSDoc, the Node-side CSP build test).                                                                                                                                                             |
| `npm test`          | Vitest (jsdom + React Testing Library), single run. `npm run test:watch` keeps it running. Vitest strips types without checking them, so run `typecheck` too.                                                                                                                                                                                      |
| `npm run lint`      | ESLint (flat config, type-aware typescript-eslint, React Hooks rules) and `prettier --check`. `npm run format` rewrites files with Prettier.                                                                                                                                                                                                       |
| `npm run build`     | Production build into `build/` (hashed assets in `build/static/`), then `scripts/verify-csp-build.js` fails the build if `index.html` has an inline script the backend CSP would block, or a file in `build/static/` outside `demo/` has no content hash (the backend lets browsers keep those a year), as anything put in `public/static/` would. |
| `npm run preview`   | Serve `build/` locally with the same API proxy.                                                                                                                                                                                                                                                                                                    |

`./gradlew bootJar` in `../backend` runs `npm run build` itself and embeds `build/` in the jar, so install dependencies first. CI runs `typecheck`, `lint`, `test`, and `build`.

## TypeScript

- `strict` plus `noUncheckedIndexedAccess`, `noUnusedLocals`/`Parameters`, and `verbatimModuleSyntax`.
- Backend JSON is never trusted as typed: `request()` resolves with `unknown`, and each endpoint function in `src/api/endpoints.ts` decodes it into a DTO from `src/api/dto.ts` with the field readers in `src/api/decode.ts`. A missing or mistyped field fails with `Unexpected response from the server: <path> should be ...` instead of surfacing as `undefined` in a component. The backend drops null fields (`non_null` inclusion), so nullable fields decode a missing key as `null`.
- ESLint forbids `any`, `as` casts (except `as const`), and non-null assertions, and runs the type-aware `recommendedTypeChecked` rules (floating promises must be awaited or marked `void`).
- TypeScript stays on 6.0 because typescript-eslint supports `<6.1`; move to the TypeScript 7 native compiler once it does.

## Layout

```text
src/
  api/          client.ts (fetch wrapper: AbortSignal, ApiError with status/code/trace id, 401 -> onUnauthorized),
                decode.ts + dto.ts (typed DTOs and their decoders), endpoints.ts, proxyPaths.ts
  hooks/        useSession, useMenu, useCart, useCheckout, useOrders, useOrderHistory, useNotifications,
                useAfterSales, useMerchantOrders, useMerchantAfterSales, useRiderConsole, useAccounts,
                useAdminTools, useAfterSalesAdmin, useLatestRequest, useLiveResource, usePolling,
                useServerSignals, useNow
  components/   presentational sections, dialogs, ErrorBoundary, ServerSignalsProvider
  pages/        OrderingPage, MerchantConsole, RiderConsole, AdminConsole
  lib/          formatting, labels, workspaces (roles -> views), form and map helpers
  test/         fakeBackend.ts + fakeFulfilment.ts + fakeAdmin.ts + fakeAfterSales.ts + fixtures.ts (the in-memory
                API used by the UI tests; fakeAfterSales.ts copies the backend's after-sales 409 codes and messages
                word for word), fakeHttp.ts (its responses), fakeEventSource.ts (the EventSource jsdom lacks),
                helpers.tsx
```

## Workspaces

`App.tsx` reads `roles` from `GET /me` (`src/lib/workspaces.ts`) and opens a workspace per role:
[docs/frontend-workspaces.md](../docs/frontend-workspaces.md) describes them, after-sales included.

A user with several roles gets a switcher; a merchant or rider lands on their console, an admin who also orders on
ordering. The shell is keyed by the signed-in user, so every workspace resets on login, logout or session expiry; a switch only hides the ordering page and the admin console (they stay mounted, keeping their forms and retry keys) and remounts the merchant and rider consoles.
The Orders panel stays mounted the same way behind the ordering page's other tabs, so a refund request being written
survives a look at them.
The tabs of a browser share one session, so a signed-in tab reads `GET /me` again whenever it is shown: when another
tab signed in as someone else meanwhile, it opens as that user, without what was typed into its forms.

The merchant, rider and admin consoles are lazy imports (`React.lazy` in `App.tsx`), each built as its own chunk in
`build/static/` and fetched the first time its workspace is shown (a loading row meanwhile), so a customer downloads
only the ordering page and the shared code.

Behaviour worth knowing before changing things:

- A 401 from any endpoint that needs a session (everything except `/login` and `/me`) signs the UI out and shows a session-expired message.
- Signing out waits for `POST /logout`: the session cookie is HttpOnly, so while that request fails the user stays signed in and is told the session may still be active.
- Switching restaurants aborts the previous menu request; a late response for a restaurant the user already left is dropped. A failed restaurant list or menu read shows **Try again**, which reads it again; the list is read only then and when the page loads.
- An error body that is not the backend's JSON (a proxy's HTML 502, 503 or 504 page) is never shown: the UI shows the status's own message (`statusMessages` in `client.ts`) and keeps the body in `ApiError.body`.
- A write without an answer gives up after 60 seconds (`REQUEST_TIMEOUT_MS` in `client.ts`; it applies to every request that brings no `signal` of its own). It ends like one whose connection breaks before or during the answer: with "Unable to reach the server", and its buttons work again for a retry.
- Retrying the same checkout, order cancel, or admin status change reuses its `Idempotency-Key`; editing the payment form starts a new attempt. The after-sales commands (`useAfterSales`) and the arbitration (`useAfterSalesAdmin`) keep one key per slot (`open:{orderId}:{attempt}`, `{command}:{caseId}`, `arbitrate:{caseId}`): a retry with the same payload reuses it, another payload gets a new one. Merchant and rider commands and the merchant's after-sales answers send no key: the backend makes them idempotent by state (a repeat returns the record unchanged), and a 404 or 409 re-reads the list. The merchant's after-sales inbox follows its `merchant.after_sales` signal like the order inbox. A cancel refused with a 409 (the restaurant started the order meanwhile) re-reads the orders and says on the order's card that it can no longer be cancelled, which later reads keep. Another failed cancel shows there only while the order can still be cancelled, since a read may show that it went through after all; the order's next cancel clears either. The cards of the merchant and rider consoles, the rider's On duty switch, the customer's refund requests and the admin's arbitration, refund retries and account rows follow the same rule (`lib/commandFailure.ts`): a 409 stays, another failure shows only while the card is in the state its command was sent from.
- Adding an item from another restaurant (`409 CART_RESTAURANT_CONFLICT`) opens a dialog: Cancel leaves the cart alone; "Clear cart & add" sends one more `POST /cart` with `replace_cart: true` and the cart ID and version the dialog was opened for, never a separate `DELETE /cart`. A failed switch keeps the dialog, the old cart and the switch's key for a retry; `409 CART_CHANGED` closes the dialog and reads the cart from the primary. An answer that arrives while another workspace is shown opens the dialog once the ordering page is back.
- An add or a quantity change shows the cart its answer returns, without another read (`applyWrite` in `useCart`). **Clear cart**, a checkout, `409 CART_CHANGED` and an answer that arrives after the page already shows another cart read `GET /cart?latest=true` instead. Cart commands run one at a time (`busy` in `useCart`, with a ref that also refuses a click from an older render): until the running one answers, the menu cards' and cart lines' buttons, **Clear cart** and Pay are disabled, since two commands in flight echo the same `cart_version` and the backend refuses the later one with `409 CART_CHANGED`. All but Pay are only `aria-disabled` meanwhile, and that ref ignores the press: a browser takes the keyboard focus from a button that becomes `disabled`. **Add to cart** is the same element as the **+** it turns into, for the same reason. A click can also put another button under the pointer (the stepper that replaces **Add to cart**, the next line after **Remove**, a dialog), so the later clicks of a double or triple click count only on the button that the first one hit, and the second one only while that button keeps its `aria-label` (`ignoreStrayClick` in `src/lib/strayClick.ts`, one handler around the whole page in `App.tsx`).
- A menu card shows the error of its own add or decrease. Any other error of the cart (a failed read, a changed cart or account) shows on the Cart tab, or above the menu while another tab is open: it can switch the menu's buttons off.
- The order confirmation sits in a `role="status"` element that the Cart tab has from the start (`confirmation` in `CartPanel`). It stays the same element while a payment switches the tab to "Loading the latest cart…" and back, because a screen reader announces only what changes in a region it already knows.
- In a window up to 1120 px wide the page is one column, with the login form and the cart under every dish. Only there the ordering page starts with a link to them (`.jump-link`): "Login or signup" for a guest, "Cart (n)" for a signed-in user, which also opens the Cart tab.
- Order cards load `GET /orders/{id}/history` on demand and again when the order's status changes.
- A signed-in user gets one change-signal stream (`EventSource` on `GET /events/stream`, `ServerSignalsProvider`, ADR 0003). Notifications and the merchant and rider consoles read again on a signal of their topic (`usePolling`'s `signalTopic`) and once whenever the stream (re)opens, at most once a second per topic (`PUSH_SIGNAL_COALESCE_MS`: the first signal of a quiet second reads at once, the rest of that second fold into one read when it ends), and then poll only every 60 seconds (`PUSH_FALLBACK_POLL_MS`); without an open stream they poll every 15 seconds. Either way they read only while the tab is visible and refresh once when it becomes visible again. Polled console lists go through `useLiveResource`: a filter switch or a command result drops any read still in flight, so an older response never replaces a newer one.
- Client-side environment variables must be prefixed `VITE_` (none are used today).
