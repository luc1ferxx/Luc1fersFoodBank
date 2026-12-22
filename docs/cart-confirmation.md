# Confirming a cart before a write

A customer confirms a restaurant switch on a phone. In the meantime, a second session adds another meal. The switch gets `409 CART_CHANGED` and leaves both meals in the cart. The customer can review the updated cart and decide again. The same check protects payment, even if the new cart has the same total or a different account has a cart at the same version.

## Read and submit one snapshot

`GET /cart` returns the line items, their total and currency, and two fields to keep together.

- `cart_id` is a positive decimal string representing a signed 64-bit database ID. Echo it as `expected_cart_id` without converting it to a JavaScript number. The legacy numeric `id` remains for compatibility and can lose precision above 2^53 − 1.
- `cart_version` is an integer from 0 to 9007199254740991. Echo it as `expected_cart_version`.

| Command | Where to send both fields | Other inputs |
| --- | --- | --- |
| `POST /cart` | JSON body | `menu_id`, `Idempotency-Key` header and optional `replace_cart` |
| `PUT /cart/items/{id}` | JSON body | `quantity` from 0 to 1,000,000, with zero meaning removal |
| `DELETE /cart/items/{id}` | Query parameters | Cart line ID in the path |
| `DELETE /cart` | Query parameters | None |
| `POST /payments/checkout` | JSON body | Demo payment fields and `Idempotency-Key` header |
| `POST /cart/checkout` | JSON body | Admin session and `Idempotency-Key` header |

A normal add to a cart from a different restaurant gets `409 CART_RESTAURANT_CONFLICT`. Ask the customer to confirm replacing the existing items. Send one more `POST /cart` with the **original** ID and version, the chosen menu item, `replace_cart: true` and a fresh key. A confirmed switch requires a cart holding another restaurant's items. The service deletes the old lines, changes currency if needed and adds one unit in the same transaction. An insert failure restores all old lines, currency, total and version. Never send a separate clear before adding.

`POST /cart` and the two `/cart/items/{id}` commands return the changed cart in the shape of `GET /cart`. Display it and echo its version with the next command, without another read. A replayed add returns the cart as it is now. After a checkout or `DELETE /cart` (`204`) read `GET /cart?latest=true`: a replayed checkout can refer to a previous order after another device has filled the cart again. Leave any new contents untouched.

## Concurrency and retries

The regular cart read can use a replica. The latest read uses the primary and starts the session's read-your-writes window. This matters after a rejected write whose transaction rolled back.

Both reads take the cart row, with the version and the total, before the lines. An edit that commits in between leaves the old version and total next to the new lines. Every command that echoes that version gets `409 CART_CHANGED`, so nobody buys a cart they did not see. `REPEATABLE READ` would avoid the mixed view at the cost of three more round trips per read, so the reads keep the default isolation.

Round trips to PostgreSQL, counted in its statement log on 2026-12-17 against the build before the commands returned the cart and the reads left `REPEATABLE READ`: an add from the ordering page took 17 in two requests and now takes 9 in one, a quantity change 13 and now 7, `GET /cart` 7 and now 4.

Every writer locks the signed-in customer's cart on the primary. It checks the submitted ID against that locked row. An ID can never select a cart. The service then resolves any idempotency key, and checks the version before performing a new mutation.

- For an add or a checkout with a missing response, resend the same key and payload. Keys are scoped by customer and operation. The add fingerprint includes the cart ID, submitted version, menu ID and replacement flag. A successful replay returns the current cart without adding another unit or clearing it again. A checkout replay reconstructs the original fingerprint from the stored order lines if needed and returns the original order in its current state. The demo payment fingerprint uses the customer, trimmed cardholder name, last four digits and expiry. A different fingerprint under a successful key gets `409 CONFLICT`.
- For a new request, a mismatched cart ID or a stale version gets `409 CART_CHANGED`. The transaction rolls back, including any new key. Reload from the primary and wait for confirmation before issuing a new write. Never substitute the new version in the original request automatically. A repeated absolute quantity update or deletion can also return this conflict if the original already succeeded.
- The UI keeps retry keys in memory while the attempted operation and snapshot stay the same. The cart returned by an add or edit replaces the snapshot. The UI sends one cart command at a time: until the running add, edit, **Clear cart** or restaurant switch answers, or gives up after 60 seconds, every other cart button and **Pay** stay disabled, since a second command would echo the version the first is changing and get `CART_CHANGED`. A checkout, **Clear cart**, `CART_CHANGED` or an answer that arrives after the page already shows another cart discards it, and the UI reads the cart from the primary. If that read fails, **Reload cart** repeats only the read. Cart commands stay disabled until it succeeds. A changed cart ID tells the user to reload the page so that the session and payment form are initialized together.

Flyway V17 initializes `carts.cart_version` to zero. An effective edit increments it once with the total. A restaurant switch counts as one edit, as does a checkout that empties the cart. Removing an absent item, clearing an empty cart and setting an unchanged quantity leave the version alone. Prices come from the stored cart lines. The version does not reserve stock.

## Compatibility and rollout

Deploy V17 and all backend writers before serving this UI. Drain older writers first or use a coordinated cutover. Earlier releases either ignore the preconditions or lack the version increment, and earlier responses lack what the new UI requires: the exact string ID and the cart after an add or edit. On rollback, drain new clients before restoring older backends. The additive column can stay in place.

Legacy adds, edits and deletes without either field keep their unconditional behavior. A legacy add can optionally send a key. A guarded add requires a key, and a replacement always requires the pair and a key. For edits and deletes, supplying only one field is invalid. Legacy checkouts can still send neither field or just the version. A version alone offers no protection when the session switches to an account at the same version. Checkout fingerprints retain the server cart ID and include the version only when supplied, preserving earlier keys for the configured retention period. Always retry with the original fields.

## Verification

- `CartConcurrencyTests` forces a commit between the two reads on PostgreSQL, checks that no command accepts the version they return, and queues competing writes behind the same row lock.
- `CartClearIntegrationTests` exercises the wire format, two sessions, invalid inputs, a confirmed switch, the primary refresh and the admin endpoint.
- `AbstractCurrencyCheckoutIntegrationTests` runs against H2 and PostgreSQL. It tests that every add and edit returns the cart the next read finds, a failed cross-currency switch, lost responses, equal versions across accounts and equal totals across different carts.
- `frontend/src/App.test.tsx` covers one command at a time, retries, late answers, stale dialogs, account changes and primary-read failures. `frontend/src/hooks/useCart.test.tsx` refuses a command from an older render while another runs. `frontend/src/api/client.test.ts` verifies the exact submitted fields and keys.
