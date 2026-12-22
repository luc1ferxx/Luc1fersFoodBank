# Frontend workspaces

After sign-in the UI reads `roles` from `GET /me` and opens one workspace per role. Users with several roles switch
between them with the tabs under the header; guests and logins without a known role get the ordering page.

| Role | Workspace |
| --- | --- |
| `ROLE_USER`, guests | Order food: menus, cart, checkout, orders with their status history (`GET /orders/{id}/history`), notifications. Adding another restaurant's item (`409 CART_RESTAURANT_CONFLICT`) asks whether to clear the cart and add it (one `POST /cart` with `replace_cart`). A failed add or decrease shows its error on the menu card used; any other error of the cart shows on the Cart tab, or above the menu while another tab is open. One cart command runs at a time: until it answers, or gives up after 60 seconds, the other cart buttons and Pay are disabled. A failed restaurant list or menu read shows Try again. In a window up to 1120 px wide, where the login form and the cart come after every dish, a link above the menu leads to them. Signed-in customers also get "Request a refund" on a completed order within the request window (whole order or chosen lines), their refund cases with a countdown, accept or decline a counter-offer, escalate, withdraw (a first request withdrawn before a rejection then offers "Request a refund again (1 left)"), and the automatic refund of a cancelled paid order. |
| `ROLE_MERCHANT` | Merchant console, "Orders" tab: filter and page through the restaurant's orders (`GET /merchant/orders/page`), accept, reject or mark preparing. The badge uses the full waiting count. "New (paid)" puts the earliest acceptance deadlines first, followed by orders without deadlines. "After-sales" tab: the restaurant's refund requests; approve, reject with a reason, or offer less than requested, until the deadline. |
| `ROLE_RIDER` | Rider console: on-duty switch, the rider's own deliveries, picked up and delivered. |
| `ROLE_ADMIN` | Admin console: list, create, and deactivate merchants (restaurant picked from the catalog) and riders; the manual order-status change and dead-letter replay; the after-sales queue by status, a case's history with its refund attempts and last error, arbitration, and the failed refunds with Retry. |

Each console is its own JavaScript chunk, downloaded the first time its workspace is shown (the workspace shows
"Loading merchant console..." meanwhile); customers and guests download only the ordering page and the shared code.
React and the other packages are one more chunk (`vendor-<hash>.js`), whose name changes only when they do, so a
release that changes only the application's code leaves it in the browser's cache. What a rolling update does to a
tab that is open meanwhile: [docs/limitations.md](limitations.md).

Switching workspaces preserves the ordering page and the admin console, and a look at another tab of the ordering
page keeps a half-written refund request. Retrying the same checkout, cancel, status change, refund request or
arbitration after a switch reuses its `Idempotency-Key`. Editing payment details or confirming a different cart
version starts a new checkout attempt. An add or a quantity change shows the cart it returns. After
`409 CART_CHANGED` the ordering page
reloads the cart from the primary for [review and confirmation](cart-confirmation.md). A signed-in user's browser
holds one change-signal stream (`GET /events/stream`, ADR 0003): the merchant and rider consoles and the notifications
read again on a signal of their list while the tab is visible, at most once a second per list (the first signal of a
quiet second reads at once; the rest of that second fold into one read when it ends; a signal, a poll or a console's
Refresh while a read runs does not abort it but reads once more after it, so reads slower than a second still
finish), and poll only every 60 seconds while the stream is open, every 15 seconds while it is not. The customer's
refund cases are read every 10 seconds while the page is shown and a case is still open or refunding. The order list
is read again whenever a notification
read (on a signal or a poll) brings a notification the previous read did not, and the refund cases too when one of
them is `order.completed`, `order.cancelled` or `aftersales.*` (or the read is a full page of new ones, which may hide
one), so an order that completes gets "Request a refund" without a refresh; the admin's after-sales section reads
when opened, on Refresh and after a decision, a refused one included. A deactivated merchant or
rider (the backend answers `403` on `/merchant/**` and `/rider/**`) gets a notice instead of the raw error, polling
stops, and Refresh checks again. A request the rate limiter refused (`429 RATE_LIMITED`) says "Too many requests. Try
again in N seconds." in every workspace, N from its `Retry-After`.
