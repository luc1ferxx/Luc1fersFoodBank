# Confirming a cart before a write

A customer confirms a restaurant switch on a phone. In the meantime, a second session adds another meal. The switch gets `409 CART_CHANGED` and leaves both meals in the cart. The customer can review the updated cart and decide again. The same check protects payment, even if the new cart has the same total or a different account has a cart at the same version.

## Read and submit one snapshot

`GET /cart` returns the line items, their total and currency, and two fields to keep together.

- `cart_id` is a positive decimal string representing a signed 64-bit database ID. Echo it as `expected_cart_id` without converting it to a JavaScript number. The legacy numeric `id` remains for compatibility and can lose precision above 2^53 − 1.
- `cart_version` is an integer from 0 to 9007199254740991. Echo it as `expected_cart_version`.

| Command | Where to send both fields | Other inputs |
| --- | --- | --- |
| `POST /cart` | JSON body | `menu_id`, `Idempotency-Key` header and optional `replace_cart` |
| `PUT /cart/items/{id}` | JSON body | `quantity`, with zero meaning removal |
| `DELETE /cart/items/{id}` | Query parameters | Cart line ID in the path |
| `DELETE /cart` | Query parameters | None |
| `POST /payments/checkout` | JSON body | Demo payment fields and `Idempotency-Key` header |
| `POST /cart/checkout` | JSON body | Admin session and `Idempotency-Key` header |

A normal add to a cart from a different restaurant gets `409 CART_RESTAURANT_CONFLICT`. Ask the customer to confirm replacing the existing items. Send one more `POST /cart` with the **original** ID and version, the chosen menu item, `replace_cart: true` and a fresh key. A confirmed switch requires a cart holding another restaurant's items. The service deletes the old lines, changes currency if needed and adds one unit in the same transaction. An insert failure restores all old lines, currency, total and version. Never send a separate clear before adding.

On success read `GET /cart?latest=true` to display the current state. The response to an add is empty, and a replayed checkout can refer to a previous order after another device has filled the cart again. Leave any new contents untouched.

## Concurrency and retries

The regular cart read can use a replica. Both reads run at `REPEATABLE READ` to keep the version, total and lines in one snapshot. The latest read uses the primary and starts the session's read-your-writes window. This matters after a rejected write whose transaction rolled back.

Every writer locks the signed-in customer's cart on the primary. It checks the submitted ID against that locked row. An ID can never select a cart. The service then resolves any idempotency key, and checks the version before performing a new mutation.

- For an add or a checkout with a missing response, resend the same key and payload. Keys are scoped by customer and operation. The add fingerprint includes the cart ID, submitted version, menu ID and replacement flag. A successful replay returns success without adding another unit or clearing the cart again. A checkout replay reconstructs the original fingerprint from the stored order lines if needed and returns the original order in its current state. The demo payment fingerprint uses the customer, trimmed cardholder name, last four digits and expiry. A different fingerprint under a successful key gets `409 CONFLICT`.
- For a new request, a mismatched cart ID or a stale version gets `409 CART_CHANGED`. The transaction rolls back, including any new key. Reload from the primary and wait for confirmation before issuing a new write. Never substitute the new version in the original request automatically. A repeated absolute quantity update or deletion can also return this conflict if the original already succeeded.
- The UI keeps retry keys in memory while the attempted operation and snapshot stay the same. It discards the previous snapshot on success or `CART_CHANGED`. If the primary read fails, **Reload cart** repeats only the read. Cart commands stay disabled until it succeeds. A changed cart ID tells the user to reload the page so that the session and payment form are initialized together.

Flyway V17 initializes `carts.cart_version` to zero. An effective edit increments it once with the total. A restaurant switch counts as one edit, as does a checkout that empties the cart. Removing an absent item, clearing an empty cart and setting an unchanged quantity leave the version alone. Prices come from the stored cart lines. The version does not reserve stock.

## Compatibility and rollout

Deploy V17 and all backend writers before serving this UI. Drain older writers first or use a coordinated cutover. Earlier releases either ignore the preconditions or lack the version increment, and earlier cart responses lack the exact string ID the new UI requires. On rollback, drain new clients before restoring older backends. The additive column can stay in place.

Legacy adds, edits and deletes without either field keep their unconditional behavior. A legacy add can optionally send a key. A guarded add requires a key, and a replacement always requires the pair and a key. For edits and deletes, supplying only one field is invalid. Legacy checkouts can still send neither field or just the version. A version alone offers no protection when the session switches to an account at the same version. Checkout fingerprints retain the server cart ID and include the version only when supplied, preserving earlier keys for the configured retention period. Always retry with the original fields.

## Verification

- `CartConcurrencyTests` forces an intervening commit between reads on PostgreSQL and queues competing writes behind the same row lock.
- `CartClearIntegrationTests` exercises the wire format, two sessions, invalid inputs, a confirmed switch, the primary refresh and the admin endpoint.
- `AbstractCurrencyCheckoutIntegrationTests` runs against H2 and PostgreSQL. It tests a failed cross-currency switch, lost responses, equal versions across accounts and equal totals across different carts.
- `frontend/src/App.test.tsx` covers retries, stale dialogs, account changes and primary-read failures. `frontend/src/api/client.test.ts` verifies the exact submitted fields and keys.
