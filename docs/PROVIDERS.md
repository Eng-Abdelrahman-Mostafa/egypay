# Provider notes

Every driver in this crate is coded against the provider's published documentation or the
provider's own official SDK/plugin code. This file records, per provider, what was verified and
where, which defaults are inferred, and how strongly each signature algorithm is proven by the
test suite.

Signature proof levels used below:

- **Known-answer**: the test suite checks the algorithm against a vector published by the provider
  (docs or official SDK). A typo in the field order or encoding fails the test.
- **Official-code vector**: the provider publishes no vector, so one was produced by running the
  provider's own plugin, SDK or documentation-sample code on made-up inputs; the test pins that
  value. A deviation from the official code fails the test.
- **Reference-implementation**: the algorithm follows the provider's official SDK/plugin source
  line by line, but the provider publishes no vector; the tests prove self-consistency and the
  exact string being signed (the "string to sign" is asserted literally).
- **Self-consistent only**: sign-then-verify round trips; no external proof.

Hosts or paths that are not confirmed by an official source are **configurable** (`base_url`,
`checkout_url`, path overrides) and the default is marked *inferred* here.

---

## Paymob (Accept) — drivers `paymob` (Intention API) and `paymob_legacy` (Accept API)

Docs: <https://developers.paymob.com/paymob-docs/developers/intention-apis/create-intention>,
<https://developers.paymob.com/paymob-docs/developers/manage-payment-apis/refund.md>,
<https://developers.paymob.com/paymob-docs/developers/manage-payment-apis/void.md>,
<https://developers.paymob.com/paymob-docs/transaction-inquiry-apis/transaction-inquiry/by-transaction-id.md>,
<https://developers.paymob.com/paymob-docs/transaction-inquiry-apis/transaction-inquiry/by-order-id-or-reference.md>,
<https://developers.paymob.com/paymob-docs/webhook-callbacks-and-hmac/hmac/hmac-transaction-callback.md>,
<https://developers.paymob.com/paymob-docs/developers/checkout-experiences/unified-checkout-redirection.md>,
<https://developers.paymob.com/paymob-docs/webhook-callbacks-and-hmac/transaction-callbacks.md>,
official Postman collection <https://github.com/PaymobAccept/API-Postman-Collections>,
legacy flow from Paymob's official WooCommerce plugin <https://github.com/PaymobAccept/accept-woocommerce>
(`helpers/pay-helper.php`).

- Base `https://accept.paymob.com` for test and live (mode = which keys/integration ids you use); regional
  hosts `ksa.`, `uae.`, `oman.paymob.com` via `base_url`.
- Create intention `POST /v1/intention/`, `Authorization: Token {secret_key}`; `amount` in **cents**,
  `payment_methods` = integration ids, `items[]` (amounts must sum), `billing_data` (`first_name`, `last_name`,
  `email`, `phone_number` all sent), `special_reference` (echoed as `merchant_order_id`), `notification_url`,
  `redirection_url`, `extras`, `expiration` (seconds). Response `id`, `client_secret`, `intention_order_id`.
- Checkout URL: the docs page says `https://eg.checkout.paymob.com/?publicKey=…&clientSecret=…`, the official
  Postman collection uses `https://accept.paymob.com/unifiedcheckout/?publicKey=…&clientSecret=…`.
  Default: the `unifiedcheckout` form (from the Postman collection; **unconfirmed** against the docs page);
  `checkout_url` overrides it.
- Refund `POST /api/acceptance/void_refund/refund` `{transaction_id, amount_cents}`; void
  `POST /api/acceptance/void_refund/void` `{transaction_id}` (card only, same day) — both `Token {secret_key}`.
- Inquiry: `POST /api/auth/tokens {api_key}` → token, then `POST /api/ecommerce/orders/transaction_inquiry`
  `{auth_token, merchant_order_id | order_id}` (or `GET /api/acceptance/transactions/{id}` with `Bearer`).
- HMAC: `hex(HMAC_SHA512(hmac_secret, concat))` over `amount_cents, created_at, currency, error_occured,
  has_parent_transaction, id, integration_id, is_3d_secure, is_auth, is_capture, is_refunded,
  is_standalone_payment, is_voided, order.id, owner, pending, source_data.pan, source_data.sub_type,
  source_data.type, success` (POST `obj`; the GET redirect uses `id`, `order` or `order_id`, and flat
  `source_data.*` keys). The ten boolean fields render `true` only for JSON `true` and `false` otherwise
  (`null` or missing included); other `null` fields render empty. This is exactly what the official
  WooCommerce plugin does (`helpers/admin-helper.php` at `eff368a7`; the Magento module's `Helper/Notify.php`
  agrees). Before 0.1.2 egypay rendered a `null` boolean as empty, which failed such callbacks.
  Covers amount + status → no extra inquiry. `order.merchant_order_id` is **not** signed, so egypay locates the
  payment by the signed `order.id` (stored as the provider reference at checkout) and never by the merchant reference.
- Legacy Accept (`paymob_legacy`): `POST /api/auth/tokens` → `POST /api/ecommerce/orders` → `POST /api/acceptance/payment_keys`
  → card iframe `https://accept.paymob.com/api/acceptance/iframes/{iframe_id}?payment_token={token}`; wallet
  `POST /api/acceptance/payments/pay` `{source:{identifier: phone, subtype:"WALLET"}, payment_token}` → `redirect_url`;
  kiosk `{source:{identifier:"AGGREGATOR", subtype:"AGGREGATOR"}}` → `data.bill_reference`. The plugin used the old host
  `accept.paymobsolutions.com`; we default to `accept.paymob.com` (the auth endpoint is confirmed there).
- Methods: cards, wallets (Vodafone Cash, Orange Cash, e& money, WE Pay), kiosk, Apple Pay (live only), bank
  installments, BNPL (valU, Sympl, Souhoola, Halan). Refunds work for everything except kiosk.
- The legacy Accept flow is described as deprecated in Paymob's official integration material; it still
  works and stays available as `paymob_legacy`. Unconfirmed for the legacy driver: refunds with
  `auth_token` in the body, and the iframe host.
- `billing_data.country` defaults to `EG`; the docs describe the field only as the country name.
  **Unconfirmed**; set it per request if Paymob asks for another form.
- Signature proof: **official-code vector** — the docs publish the concatenated test string
  (`1000002024-06-13T11:33:44.592345EGPfalsefalse1920364654097558truefalsefalsefalsetruefalse217503754302852false2346MasterCardcardtrue`)
  but not the secret; the tests assert our concatenation equals that string exactly, and pin the HMACs
  the official plugin code computes (made-up secret) for that transaction and for one with `null` fields.

## Fawry (FawryPay) — driver `fawry`

The live developer portal (`developer.fawrystaging.com`) did not respond during research; the API was taken from
archived copies of Fawry's official pages (2021 to May 2026):
<https://web.archive.org/web/20231211045832/https://developer.fawrystaging.com/docs/server-apis/create-payment-refno-apis>,
`…/docs/server-apis/mobile-wallet-payment`, `…/refund-issue-api`, `…/cancel-payment-api`, `…/create-payment-card-apis`,
`…/create-payment-valu-apis`, `…/docs/express-checkout/payment-notifications/server-notification-v2`,
`…/get-payment-status-v2`, `…/fawrypay-hosted-checkout`, and the live checkout script
<https://atfawry.fawrystaging.com/atfawry/plugin/assets/payments/js/fawrypay-payments.js>.

- Hosts: staging `https://atfawry.fawrystaging.com` for everything. Live: the server APIs (charge, status,
  refund, cancel) on `https://www.atfawry.com` (e.g. the refund page's production URL), the hosted checkout on
  `https://atfawry.com` without `www` (the hosted-checkout page's production URL, Fawry's live checkout script
  and its Android SDK README). egypay 0.1.2 uses `checkout_base_url` for the hosted checkout (default as above;
  when only `base_url` is set it is used for both). All signatures are plain `hex(SHA256(concat + secureKey))`
  (not HMAC). Amounts are decimal strings with 2 decimals.
- Charge `POST /ECommerceWeb/Fawry/payments/charge`:
  - `PayAtFawry` (reference code): `merchantCode + merchantRefNum + customerProfileId + paymentMethod + amount + secureKey`
    → `referenceNumber`, `expirationTime`. egypay sends `paymentMethod` as `PAYATFAWRY`; the reference-code page's
    samples write `PayAtFawry` while the card page lists `PAYATFAWRY`. The value is signed, so **unconfirmed**:
    check it in staging.
  - `MWALLET` request-to-pay: `… + amount + debitMobileWalletNo + secureKey`. egypay always sends the wallet
    number, so only request-to-pay is used (the QR variant, which signs without it, is not).
  - `VALU`: `… + amount + valuCustomerCode + secureKey`. valU is a two-step flow (a confirmation call with
    `valUBillData`: tenure and OTP); egypay implements only the first step. **Incomplete.**
  - Path: every staging sample for wallet and valU uses `/ECommerceWeb/api/payments/charge` and the production
    URLs on the pages disagree (`/api/` vs `/Fawry/`); egypay posts every method to
    `/ECommerceWeb/Fawry/payments/charge`. **Unconfirmed** for wallet and valU; `charge_path` overrides it.
- Hosted checkout (cards and everything else): `POST /fawrypay-api/api/payments/init` with a chargeRequest signed
  `merchantCode + merchantRefNum + customerProfileId + returnUrl + (itemId + quantity + price("10.00")) per item sorted by itemId + secureKey`,
  response = a URL such as `…/atfawry/plugin?payment-id=…&locale=en` (documented as the "FawryPay Express Checkout
  Link API"); a bare payment id is turned into `/atfawry/plugin/?payment-id={id}&locale=…&mode=SEPARATED`, the URL
  Fawry's live checkout script builds.
- Status `GET /ECommerceWeb/Fawry/payments/status/v2?merchantCode&merchantRefNumber&signature`,
  signature `sha256(merchantCode + merchantRefNumber + secureKey)`.
- Refund `POST /ECommerceWeb/Fawry/payments/refund` `{merchantCode, referenceNumber, refundAmount, reason, signature}`,
  signature `merchantCode + referenceNumber + refundAmount(2dp) + reason + secureKey`.
- Cancel unpaid reference `POST /ECommerceWeb/api/orders/cancel-unpaid-order` `{merchantAccount, orderRefNo, lang, signature}`;
  success is HTTP 200 with an empty body. The signature order is **unconfirmed**: the docs' table and JS sample
  use `orderRefNo + merchantAccount + lang + secureKey`, the PHP and Python samples
  `merchantAccount + orderRefNo + lang + secureKey`; egypay follows the PHP and Python samples.
- Server notification V2: `messageSignature = sha256(fawryRefNumber + merchantRefNumber + paymentAmount(2dp) +
  orderAmount(2dp) + orderStatus + paymentMethod + paymentRefrenceNumber + secureKey)`; documented statuses `NEW`,
  `PAID`, `CANCELED`, `REFUNDED`, `EXPIRED`, `PARTIAL_REFUNDED`, `FAILED` (matched case-insensitively). egypay
  also reads `DELIVERED` as paid; it appears only in the docs' prose, not in a status list (**unconfirmed**).
  Covers amount + status.
- Signature proof: **official-code vector** for the reference-code, status, refund and cancel signatures (the PHP
  lines of the docs' own samples run with a made-up key); **reference-implementation** for the rest. The
  signatures printed in the docs are placeholders (one value is reused across unrelated calls) and reproduce
  from none of the sample inputs, so there is no published vector. Verify against staging before go-live.

## Kashier — driver `kashier`

Docs: <https://developers.kashier.io/llms.txt>, <https://developers.kashier.io/openapi.yaml>,
official plugin <https://github.com/Kashier-payments/Kashier-WooCommerce-UI-Plugin> (`lib/src/Security/Hash.php`),
<https://developers.kashier.io/docs/accept-payments/payment-sessions.md>, <https://developers.kashier.io/docs/direct-api/hashing.md>,
<https://developers.kashier.io/docs/webhooks.md>, <https://developers.kashier.io/docs/webhooks/payloads.md>,
<https://developers.kashier.io/docs/accept-payments/refunds.md>, <https://developers.kashier.io/docs/accept-payments/order-reconciliation.md>.

- Hosts: `test-api.kashier.io` / `api.kashier.io`, `test-fep.kashier.io` / `fep.kashier.io`.
- Keys: Payment API key (`api-key` header; signs and verifies every Kashier signature), secret key
  (`Authorization` header, raw), merchant id.
- Payment sessions `POST /v3/payment/sessions` (`amount` decimal string, `order`, `merchantId`, `merchantRedirect`,
  `serverWebhook`, `expireAt`, `maxFailureAttempts`, `type:"one-time"`, `display`, `customer`, `allowedMethods`
  e.g. `card,wallet,bank_installments,bnpl`) → `_id`, `sessionUrl`. The `apple_pay` and `instapay` values egypay
  sends for those methods are **unconfirmed**.
- Verify `GET /v3/payment/sessions/{id}/payment` → `{data:{status, merchantOrderId, amount, currency, method, orderId, …}}`;
  `orderId` is Kashier's order id (`NA` until there is one). There is no transaction id in this answer, so the
  inquiry reports the order id alone as the transaction id.
- Refund / void `PUT https://fep…/v3/orders/{kashierOrderId}` `{apiOperation: REFUND|VOID, transaction:{amount?, targetTransactionId?}}`
  (`reason` on refunds only). Without `targetTransactionId` Kashier refunds the order's pay transaction, so a
  transaction id of the form `order:transaction` (from a webhook) targets that transaction and a bare order id
  (from an inquiry) does not. The outcome is `response.result` when present (then `response.status` is the resulting *order* state,
  `PARTIALLY_REFUNDED`, `CANCELLED`, …, which egypay read as failure before 0.1.2), otherwise a `SUCCESS`/`FAILURE`
  `response.status`, otherwise the top-level `status` (which only says the request was processed).
- Webhook `x-kashier-signature = hex(HMAC_SHA256(apiKey, sorted(data.signatureKeys) as key=rfc3986(value) joined by &))`.
  Values are written as Kashier's Node servers write them, so a whole-number amount signs as `100`, not `100.0`.
  Outcome from `data.status` (`SUCCESS|FAILURE|PENDING`) and the `event` (`pay`, `authorize`, `capture`, `refund`,
  `partial_refund`, `void`, `reject`, `reversal`); a successful `reject` (instalment or BNPL application turned down)
  is a failed payment. Covers amount + status only when `signatureKeys` lists them:
  egypay rejects a webhook whose `signatureKeys` leaves out `merchantOrderId`, `kashierOrderId`, `amount`, `currency`
  or `status`.
  The HMAC is keyed with the *Payment API key*, as the docs say.
- Redirect signature: HMAC-SHA256 with the API key over
  `paymentStatus=…&cardDataToken=…&maskedCard=…&merchantOrderId=…&orderId=…&cardBrand=…&orderReference=…&transactionId=…&amount=…&currency=…`
  (`null` for a missing parameter, an empty one stays empty, as in the docs' sample). The official plugin builds
  this string differently; egypay follows the docs.
- Order hash: `hex(HMAC_SHA256(apiKey, "/?payment={mid}.{order}.{amount}.{currency}"))`.
- Signature proof: **known-answer** — both official vectors (key `11111`):
  order hash `/?payment=mid-0-1.99.20.EGP` → `606a8a1307d64caf4e2e9bb724738f115a8972c27eccb2a8acd9194c357e4bec`,
  webhook string → `9610477b2255b2a8ef84fd89adfaa5f1305ff9c20324205851890f1ea03109f4`.

### Kashier saved cards (since 0.2.1)

Docs: <https://developers.kashier.io/docs/accept-payments/payment-sessions.md> (`saveCard`),
<https://developers.kashier.io/docs/direct-api/pay-with-token.md>, <https://developers.kashier.io/docs/direct-api/retrieve-tokens.md>,
<https://developers.kashier.io/docs/api-reference/tokens/payWithToken.md>, <https://developers.kashier.io/docs/api-reference/tokens/retrieveTokens.md>,
<https://developers.kashier.io/docs/accept-payments/recurring.md>, <https://developers.kashier.io/docs/direct-api/hashing.md>,
<https://developers.kashier.io/docs/accept-payments/order-reconciliation.md> (`GET /v2/aggregator/transactions`), the OpenAPI document.

- Saving: a checkout with `save_card()` and a customer id sends `saveCard` (`forced` by default, `save_card_mode=optional`
  lets the customer choose) and `customer.reference` = the customer id. A checkout without a customer id is refused.
- Where the token comes from: the `pay` webhook carries `cardDataToken`, but it is **not** in `signatureKeys`, so egypay
  never stores it from there. After the payment is paid (by the signed webhook, as before, or by an inquiry), egypay asks
  Kashier: `GET {api}/v2/aggregator/transactions?search={merchantOrderId}` (secret key; a partial-match search, so egypay
  keeps only the record whose `merchantOrderId` equals the reference and whose `type` is `PAYMENT`) gives
  `sourceOfFunds.cardInfo.cardDataToken`; `GET {fep}/v3/cards/customer?customerReference&merchantId` with
  `Kashier-Hash = hex(HMAC_SHA256(apiKey, "/?tokenization={mid}.{customerReference}"))` lists the customer's tokens. The
  card is kept only when the token is in that customer's list (brand from the record, last four and expiry from the list).
  A failed lookup never changes the payment; the next webhook or sync retries it.
- Charging: `POST {fep}/v3/orders` with `Kashier-Hash` = the order hash with `.{customerReference}` appended
  (`/?payment={mid}.{order}.{amount}.{currency}.{customerReference}`), body `{apiOperation:"PAY", paymentMethod:{type:"CARD",
  card:{cardToken, enable3DS}}, order:{reference, amount, currency, description}, customer:{reference}, interactionSource,
  reconciliation:{webhookUrl, merchantRedirect, redirect}, merchantId, timestamp}`. `response.status` `CAPTURED` settles
  at once with `response.amount`; `AUTHORIZED` is authorised; `AUTHENTICATION_INITIATED` with
  `response.authentication.redirectUrl` (3-D Secure) returns a redirect and the payment settles from the signed webhook;
  `FAILURE`/`DECLINED`/… is a refusal. A lost answer stays pending and is resolved by the transactions search (a charge
  has no session; `response.orderId`, a UUID, is kept as the provider reference and targets refunds and voids).
- Signature proof: **official-code vector** — the order hash with a customer reference and the tokenization hash are
  pinned to values produced by running the PHP `generateKashierOrderHash` sample from Kashier's hashing docs (the same
  code reproduces the published `606a8a13…` vector).
- **Unconfirmed**:
  - `interactionSource` for a merchant-initiated charge: the pay-with-token reference shows `MOTO` (no CVV) and
    `ECOMMERCE` (needs the CVV); the recurring guide charges with `CONTAUTH`. egypay sends `MOTO`
    (`token_interaction_source` changes it).
  - `timestamp`: required by the OpenAPI document, format undocumented; egypay sends Unix milliseconds as a string.
  - `saveCard` default: the docs don't say which value merchants should use for card-on-file; egypay defaults to `forced`.
  - The transactions search is documented as a search, not an exact lookup, and its pagination limits are not
    documented beyond `limit`; egypay asks for 50 records sorted newest first.

---

## Geidea (Egypt) — driver `geidea`

Docs: <https://docs.geidea.net/docs/geidea-checkout-v2>, <https://docs.geidea.net/reference/create-session-v2>,
<https://docs.geidea.net/docs/sample-callback-responses>, <https://docs.geidea.net/reference/get-order-by-id-1>,
<https://docs.geidea.net/reference/refund-1-1>, <https://docs.geidea.net/docs/refund-2>,
<https://docs.geidea.net/reference/void-payment-1>, <https://docs.geidea.net/reference/cancel-order-2>,
<https://docs.geidea.net/docs/api-response-codes-and-messages.md>.
Official plugins used for algorithms: <https://github.com/GeideaSolutions/WooCommerce-Geidea-Payment>
(`functions/ProcessPayment.php`, `functions/ReturnHandler.php`), <https://github.com/GeideaSolutions/Magento-Geidea-Module>
(`Controller/Payment/Callback.php`), <https://github.com/GeideaSolutions/Opencart-Geidea-Plugin>.

- API hosts: Egypt `https://api.merchant.geidea.net` (default), KSA `https://api.ksamerchant.geidea.net`,
  UAE `https://api.geidea.ae`. No separate sandbox host is documented: test vs live is decided by the
  credentials, so `mode` only changes nothing but the label for Geidea (documented).
- Auth: HTTP Basic `merchantPublicKey:apiPassword`.
- Create session: `POST /payment-intent/api/v2/direct/session`, amount in **major units, 2 dp**.
  Request signature: `base64(HMAC_SHA256(apiPassword, merchantPublicKey + amount(2dp) + currency + merchantReferenceId + timestamp))`.
  The docs say "SHA-256", every official sample and plugin uses HMAC-SHA256 + Base64; we follow the code.
- Hosted page: JS SDK `https://www.merchant.geidea.net/hpp/geideaCheckout.min.js`
  (`new GeideaCheckout(...).startPayment(sessionId)`), or redirect
  `https://www.merchant.geidea.net/hpp/checkout/?{sessionId}` — the redirect form is **inferred** from the
  KSA example in the docs; configurable as `checkout_url`.
- Callback: JSON `{order:{...}, signature, timeStamp}`; verification
  `base64(HMAC_SHA256(apiPassword, merchantPublicKey + amount(2dp) + currency + orderId + status + merchantReferenceId + timeStamp))`.
  Paid when `order.status == "Success"` and `order.detailedStatus == "Paid"` (case-insensitive).
  The signature covers `status` but not `detailedStatus` (which tells paid from authorised or refunded), so egypay
  treats the callback as a trigger and settles from the order inquiry.
- Get order `GET /pgw/api/v1/direct/order/{orderId}`; refund `POST /pgw/api/v2/direct/refund`
  (`{orderId, refundAmount, timestamp, signature}`, signature `base64(HMAC_SHA256(apiPassword, timestamp + merchantPublicKey + refundAmount(2dp) + orderId))`);
  the official WooCommerce plugin instead calls `/pgw/api/v1/direct/refund` without a signature — the path is
  configurable. The docs' example refund signature does not reproduce from its own inputs, so the refund signature
  is **unconfirmed**; the API reference also marks `callbackUrl` as required on refunds while the guide does not.
  Void `POST /pgw/api/v3/direct/void` `{orderId}` (pre-authorised only); cancel `POST /pgw/api/v1/direct/cancel`
  `{orderId, reason}`, `reason` one of `CancelledByUser`, `TimedOut`, `TimedOutOn3DS` (egypay sends
  `CancelledByUser`; before 0.1.2 it sent an undocumented value, and a `reason` on void).
- **Unconfirmed**: the timestamp format (egypay sends `M/d/yyyy h:mm:ss tt` like the samples), and the
  `detailedStatus` values `Voided`, `Cancelled` and `Expired` used in the fixtures.
- Methods (enabled in the merchant portal, not per request): cards, Meeza (incl. QR), ValU, Souhoola,
  bank installments, Apple Pay.
- Signature proof: **official-code vector** — the session signature from the WooCommerce plugin's
  `generateSignature` and the callback signature from the Magento module's `checkSignature` (run on
  `fixtures/geidea/webhook_paid.json`), both with made-up keys.

## PaySky (OMNI gateway, PayForm Plus "Lightbox") — driver `paysky`

Docs: <https://paysky.io/docs/paysky-omni-gateway-payform-plus-integration-guide/>,
<https://paysky.io/docs/paysky-omni-gateway/> (notification services).

- Lightbox script: test `https://grey.paysky.io:9006/invchost/JS/LightBox.js`, live
  `https://cube.paysky.io:6006/js/LightBox.js`. There is no server-side "create" call: the driver returns a
  `Lightbox` action with `MID`, `TID`, `AmountTrxn` (**piasters**), `MerchantReference`, `TrxDateTime`
  (`yyyyMMddHHmm`) and `SecureHash` for the frontend.
- SecureHash: sort the fields by name, join `key=value` with `&`, `UPPER(hex(HMAC_SHA256(hex_decode(secretKey), msg)))`.
  Request fields: `Amount`, `DateTimeLocalTrxn`, `MerchantId`, `MerchantReference`, `TerminalId`. The
  integration guide's own request example (`EAD7AB68…`) does not reproduce from its printed inputs with the
  documented algorithm (which does reproduce the notification vector), so the request hash follows the text.
  `AmountTrxn` is sent as a string; the guide types it as an integer.
- Server notification (POST): hash fields `Amount`, `Currency`, `DateTimeLocalTrxn`, `MerchantId`, `TerminalId`;
  `ActionCode == "00"` approved; `TxnType` 1 sale, 2 refund, 3 void sale, 4 void refund. The ack body must be
  `{"Message":"Success","Success":true}`. The signature does **not** cover `ActionCode` or `MerchantReference`,
  so the pipeline confirms with an inquiry before settling.
- Inquiry: `POST https://cube.paysky.io/cube/paylink.svc/api/FilterTransactions` (test `grey.paysky.io`),
  hash over `DateTimeLocalTrxn`, `MerchantId`, `TerminalId`.
- Refund / void: **no public API** → the driver returns `Error::Unsupported` (an absence, so unconfirmed by nature).
- Signature proof: **known-answer** — official vector from the notification guide:
  key `34376635346431302D353564662D346334652D623965302D656239653030306637323161`,
  message `Amount=100&Currency=818&DateTimeLocalTrxn=20180311035022&MerchantId=45374&TerminalId=84949616`,
  result `395A323FD7A67A7CEF2C056CF2C56262AE0EE0D2A0C0302AD129439CB6CF9DF9`.

## OPay Egypt (Cashier / Express checkout) — driver `opay`

Docs: <https://doc.opaycheckout.com/cashier-create.html>, <https://doc.opaycheckout.com/api-signature.html>,
<https://doc.opaycheckout.com/query-payment-status.html>, <https://doc.opaycheckout.com/payment-refund.html>,
<https://doc.opaycheckout.com/payment-notifications-callbacks.html>, <https://doc.opaycheckout.com/callback-signature.html>,
<https://doc.opaycheckout.com/regional-payment-methods.html>. Official SDK used for algorithms:
<https://github.com/opay-services/opay-sdk-golang> (`sdk/ips/define.go`, `sdk/util/signature.go`) and the Java SDK
(`SignatureUtils.java`). The official SDKs target older hosts than the Egypt docs.

- Hosts: sandbox `https://sandboxapi.opaycheckout.com`, live `https://api.opaycheckout.com` (both from the
  Egypt docs; `testapi.`/`liveapi.` appear in older material — configurable).
- Create: `POST /api/v1/international/cashier/create`, headers `Authorization: Bearer {publicKey}`,
  `MerchantId`; amount `{total (piasters), currency}`; response `data.cashierUrl`.
- Signed calls (status, refund): `Authorization: Bearer hex(HMAC_SHA512(secretKey, body))`, the exact bytes sent.
  The docs require the JSON keys sorted alphabetically; egypay sorts them at every depth (before 0.1.2 it did not).
- Status `POST /api/v1/international/cashier/status` → `INITIAL`, `PENDING`, `SUCCESS`, `FAIL`, `CLOSE`.
- Refund `POST /api/v1/international/payment/refund/create` (path configurable; samples on the same page use
  `/transaction/refund`, **unconfirmed**). The request carries one `amount {total, currency}`, the amount to refund;
  the response echoes it as `refundAmount` (before 0.1.2 egypay sent the original amount there).
- Callback: `{payload:{...}, sha512, type}`; verification
  `hex(HMAC_SHA3_512(secretKey, '{Amount:"…",Currency:"…",Reference:"…",Refunded:t|f,Status:"…",Timestamp:"…",Token:"…",TransactionID:"…"}'))`.
  Covers amount + status. `Refunded` arrives as a boolean or as the string `"true"`/`"t"`. OPay retries for 72 hours
  until a 2xx.
- Egypt `payMethod`: `BankCard`, `ReferenceCode`, `Shahry`, `VALU`, `MWALLET`, `BankInstallment`, `VodafoneCash`.
- Signature proof: **official-code vector** — the callback signature computed with the SDK's format string and the
  JDK's HmacSHA3-512 (a second implementation agrees).

## Fawaterak — driver `fawaterak`

Docs: <https://fawaterak-api.readme.io/llms.txt>, <https://fawaterak-api.readme.io/reference/inetail-payment-1.md>,
<https://fawaterak-api.readme.io/reference/web-hook.md>, <https://fawaterak-api.readme.io/reference/get-transaction-data.md>,
and Fawaterak's own WooCommerce plugin `fawaterk-for-woocommerce` 4.2.7.

- Hosts: staging `https://staging.fawaterk.com` (docs), production `https://app.fawaterk.com` (Fawaterak's own plugin:
  `FAWATERAK_APP_URL = "https://app.fawaterk.com/api/v2/"`) — configurable.
- Auth `Authorization: Bearer {apiKey}`. Methods `GET /api/v2/getPaymentmethods`; pay `POST /api/v2/invoiceInitPay`
  (`cartTotal` in major units); lookup `GET /api/v2/getInvoiceData/{invoice_id}`.
- `payment_data` returns `redirectTo` (card / wallet), `fawryCode` + `expireDate`, `meezaReference` + `meezaQrCode`,
  `amanCode`, or `masaryCode` → mapped to `Redirect` or `ReferenceCode` actions.
- `getInvoiceData` documents `paid`, `total`, `currency`, `payment_method` and `invoice_transactions[]`. egypay settles
  only on `paid`; the `status_text`, `referenceNumber` and `invoice_transaction_id` fields it also reads (for the
  non-paid status and the transaction id) are **not documented**.
- Webhook `hashKey = hex(HMAC_SHA256(vendorKey, "InvoiceId={invoice_id}&InvoiceKey={invoice_key}&PaymentMethod={payment_method}"))`;
  cancel/expiry webhooks sign `referenceId={referenceId}&PaymentMethod={paymentMethod}`. The hash covers
  **neither the status nor the amount** → the pipeline always confirms with `getInvoiceData` before settling.
  The docs give failed webhooks the same hash as paid ones, so a failed webhook carrying `hashKey` is verified the
  same way; refund webhooks carry no hash → rejected (fail closed). The webhook key is the API key (docs and plugin).
- Webhooks are sent as JSON only when the webhook URL contains `_json` (docs), otherwise as a form; egypay accepts
  both.
- Refund / void: no public API → `Error::Unsupported`.
- Signature proof: **official-code vector** — the plugin's `verify_fawaterak_hash_key`, run with a made-up key.

## PayTabs Egypt — driver `paytabs`

Docs: <https://docs.paytabs.com/PT2-API-Endpoints/Integration-Types-Manuals/Hosted-Payment-Page/HPP-Step-3-Initiating-Payment/HPP-Initiating-Payment>,
<https://docs.paytabs.com/manuals/PT-API-Endpoints/Integration-Types-Manuals/Hosted-Payment-Page/HPP-Step-7-Manage-Transactions/HPP-Step-7-Query-Transaction/>,
<https://support.paytabs.com/en/support/solutions/articles/60000718961-how-to-verify-the-response-received-from-paytabs-signature-verification->.
Official SDK/plugins: <https://github.com/paytabscom/php-sdk>, <https://github.com/paytabscom/paytabs-woocommerce>.

- Host `https://secure-egypt.paytabs.com` (region-specific; configurable). Auth `Authorization: {serverKey}`.
- Create `POST /payment/request` (`tran_type` sale|auth, `tran_class` ecom, `cart_amount` major units) →
  `redirect_url`, `tran_ref`. Query `POST /payment/query`. Refund/void/capture: `POST /payment/request` with
  `tran_type` refund|void|capture and `tran_ref`.
- Status `payment_result.response_status`: A authorised (the only success), H on hold, P pending, V voided,
  E error, D declined, X expired, C cancelled.
- IPN header `Signature = hex(HMAC_SHA256(serverKey, raw body))`. Return POST: drop `signature` and empty
  fields, sort by key, PHP `http_build_query` (space → `+`), `hex(HMAC_SHA256(serverKey, …))`.
- An IPN whose `profile_id` differs from the configured `profile_id` is refused, as the SDK's `isSameProfile`
  does. A `register` transaction (saving a card) with status A is never read as a payment.
- **Unconfirmed**: refund, void and capture through `/payment/request` with `tran_ref` and the order of
  `cart_id` in a query; the `payment_methods` values egypay sends.
- Aman (Egypt only, reference payable within 24 h, no refunds) and ValU are reachable as PayTabs methods.
- Signature proof: **known-answer** for the return signature (the support article's published example) plus
  **official-code vectors** from the php-sdk (`6a4aba50`) for the return and the IPN.

## XPay — driver `xpay`

Docs: <https://docs.xpay.app/en> (`llms-full.txt`, the OpenAPI document "XPay Merchant API 1.0"), in particular
`/integrate/checkout-session/overview`, `/api-reference/checkout-sessions/createCheckoutSession`,
`/api-reference/checkout-sessions/getCheckoutSession`, `/api-reference/refunds/createRefund`,
`/api-reference/payment-intents/cancelPaymentIntent`, `/integrate/webhooks/verifying-signatures`,
`/integrate/webhooks/event-reference`, `/integrate/asynchronous-payments`, `/integrate/api-versions`.
Official plugin: <https://github.com/xpayeg/xpay-for-woocommerce> (`includes/api/class-xpayeg-signature.php`).
The older community API (`x-api-key`, unsigned callbacks) is not used.

- Host `https://api.xpay.app` for test and live; the key decides (`sk_test_…` / `sk_live_…`). Auth
  `Authorization: Bearer {secretKey}`, `X-API-Version` (egypay pins `2026-12-10`; `api_version` overrides, the plugin
  pins `2026-06-01`). Statuses are lowercase in `2026-12-10` and uppercase in `2026-06-01`; egypay reads both.
  `Idempotency-Key` is sent on create and refund.
- Create `POST /checkout/sessions` `{mode:"payment", uiMode:"hosted", currency, lineItems:[{quantity, priceData:{currency,
  unitAmount (minor units), productData:{name}}}], afterCompletion, customerDetails, externalCustomerId, metadata,
  locale, paymentMethodTypes, expiresAfterMinutes}` → `id` (`cs_…`), `url`. `paymentMethodTypes`: `card`, `fawry`, `valu`, `apple_pay`
  (the documented enum; whether Meeza cards go through `card` is not documented, so egypay does not map
  `PaymentMethod::Meeza`). `expiresAfterMinutes` is at least 30. egypay sends the payment reference in `metadata.reference` and a return URL
  with `session_id={CHECKOUT_SESSION_ID}`, which XPay fills in.
- Inquiry `GET /checkout/sessions/{id}`: `paymentStatus` `paid` is paid; `status` `complete` with `unpaid` is a Fawry
  reference still to be paid; `expired` is expired. The amount is `amountTotal` less `totalDetails.amountPlatformFee`
  (when the platform fee is passed to the customer, XPay adds it on top of the line items; egypay never asks for
  that, but an account default may). Refund state comes from `paymentIntent.latestCharge.amountRefunded`.
- Refund `POST /refunds` `{paymentIntentId, amount (minor units, partial allowed), reason}`; void (authorised only)
  `POST /payment-intents/{id}/cancel`. Webhook endpoints are registered in the dashboard (or `POST /webhook-endpoints`),
  not per payment.
- Webhook header `XPay-Signature: t={unix seconds},v1={hex}`, `v1 = hex(HMAC_SHA256(whsec_secret, "{t}.{raw body}"))`, compared
  in constant time; several `v1` values may be present during a secret rotation. Receivers should refuse a `t` more
  than 300 seconds away (`webhook_tolerance`, `0` turns it off). The whole body is signed, so `checkout.session.completed`
  and `checkout.session.async_payment_succeeded` settle directly; `charge.refunded` is a refund.
- Signature proof: **official-code vector** — the plugin's `XPayEG_Signature::verify` accepts the header egypay
  builds for the plugin test suite's own secret, body and time (`t` in Unix seconds, the `whsec_` secret used as
  is). XPay publishes no vector.

---

## MyFatoorah — driver `myfatoorah` (since 0.2.1)

Docs: <https://docs.myfatoorah.com/docs/api-key> (hosts and test token), <https://docs.myfatoorah.com/docs/v3-hosted-payment-page>,
<https://docs.myfatoorah.com/reference/create-payment>, <https://docs.myfatoorah.com/reference/get-invoice-by-invoiceid>,
<https://docs.myfatoorah.com/reference/get-invoice-by-externalidentifier>, <https://docs.myfatoorah.com/reference/create-refund>,
<https://docs.myfatoorah.com/docs/refunds>, <https://docs.myfatoorah.com/reference/initiate-payment>,
<https://docs.myfatoorah.com/reference/get-refund-status>, <https://docs.myfatoorah.com/docs/webhook-v2>,
<https://docs.myfatoorah.com/docs/webhook-signature>, <https://docs.myfatoorah.com/docs/webhook-v2-payment-status-data-model>,
<https://docs.myfatoorah.com/docs/webhook-v2-refund-data-model>, <https://docs.myfatoorah.com/docs/v3-updating-payment-status-guidelines>,
<https://docs.myfatoorah.com/docs/iso-lookups>. Official library: <https://github.com/my-fatoorah/library> 2.2.11
(`src/MyFatoorahWebhook.php`, `src/MyFatoorahHelper.php` and the `mf-config.json` it reads).

- Hosts (from the library's `mf-config.json`): test `apitest.myfatoorah.com` for every country; live `api-eg` (Egypt,
  the default), `api` (Kuwait, Bahrain, Oman, Jordan), `api-sa`, `api-ae`, `api-qa`. `country` (ISO alpha-3) picks the
  live host; `base_url` overrides. Auth `Authorization: Bearer {api_key}`.
- Create `POST /v3/payments` `{PaymentMethod?, Order:{Amount, Currency, ExternalIdentifier}, Customer:{Reference, Name,
  Email}, IntegrationUrls:{Redirection, Webhook}, Language}` → `Data.InvoiceId`, `Data.PaymentURL`. `PaymentMethod` is
  `CARD`, `APPLE_PAY`, `GOOGLE_PAY` or `KNET`; without it the page offers every method on the account. `ExternalIdentifier`
  is the egypay reference. The redirection URL carries `?reference=` so the return route can trigger an inquiry; the
  `paymentId` MyFatoorah appends is not trusted.
- Inquiry `GET /v3/invoices/{InvoiceId}`, or `GET /v3/invoices/externalIdentifier/{reference}` when the create answer was
  lost. The answer must name the stored invoice id and the reference (otherwise it is refused). Paid = invoice `PAID` with a
  `SUCCESS` transaction; `AUTHORIZE` = authorised; `CANCELED`/`EXPIRED` = expired; a pending invoice whose last attempt is
  `FAILED` = failed; otherwise pending. The amount is `Amount.ValueInDisplayCurrency` when `DisplayCurrency` is the
  payment's currency, otherwise the base-currency value (which the amount check then refuses). The payment id of the
  successful transaction is the transaction id. Refunds since then come from `POST /v2/GetRefundStatus
  {Key: InvoiceId, KeyType: "InvoiceId"}` (sum of `Refunded` entries in the payment's currency); a failure there never
  stops the inquiry.
- Refund `POST /v3/refunds {PaymentId, Amount, ExternalIdentifier, Comment}` → `Data.Refund.Id`. A refund is reviewed by
  MyFatoorah's finance team, so it starts `pending`; partial refunds are allowed. The payment's refunded total follows
  the refund status; the app records its own refund's outcome with `complete_refund` (the total is never counted twice).
- Picker: `POST /v2/InitiatePayment {InvoiceAmount, CurrencyIso}` → `PaymentMethods[{PaymentMethodCode, PaymentMethodEn,
  ServiceCharge, TotalAmount, CurrencyIso, ImageUrl}]`; `vm` → card, `ap` → Apple Pay, `gp` → Google Pay, `kn` → KNET (other
  codes can't be targeted by the v3 payment API and are left out). `provider_charge` is `TotalAmount` minus the amount.
- Webhook (version 2 only): headers `MyFatoorah-Signature` and `MyFatoorah-Webhook-Version: v2` (both required, as in the
  library). The signature is `base64(HMAC_SHA256(secret, "k=v,k=v,…"))` over fixed fields per `Event.Code`: 1 (payment
  status) `Invoice.Id, Invoice.Status, Transaction.Status, Transaction.PaymentId, Invoice.ExternalIdentifier`; 2 (refund)
  `Refund.Id, Refund.Status, Amount.ValueInBaseCurrency, ReferencedInvoice.Id`; 3–5 (balance transfer, supplier, recurring)
  their own fields. Values are written as PHP's `sprintf('%s')` writes them (`null` → empty, `30.0` → `30`). The amount is
  not signed, so the event only names the invoice (located by the signed `Invoice.Id` / `ReferencedInvoice.Id`) and the
  inquiry settles it. Codes 3–5 locate no payment and are ignored.
- Signature proof: **official-code vector** — five signatures (a payment event, one with a numeric invoice id and a `null`
  external identifier, a refund event, a fractional and a whole float amount) computed with the library's own
  `getV2DataModel` field order and accepted by its `checkSignatureValidationV2`; the signed strings also match the
  examples in the signature docs. MyFatoorah publishes no vector.
- **Unconfirmed**:
  - What `GetRefundStatus` answers for an invoice with no refunds (an empty list or a refusal); both are read as "no refund".
  - Whether a paid invoice's `ValueInDisplayCurrency` includes a service charge the customer paid. Use
    `amount_policy=at_least` if customers pay it.
  - The v3 status vocabulary beyond the documented examples (`PAID`, `PENDING`, `CANCELED`; transactions `SUCCESS`,
    `FAILED`, `INPROGRESS`, `CANCELED`, `AUTHORIZE`); anything else is read as pending.
- Not shipped: saved cards. MyFatoorah tokenization needs account approval and the embedded (JavaScript) or PCI direct
  card flow; the hosted page this driver uses doesn't return a token.

## Stripe — driver `stripe` (since 0.3.0)

Docs: <https://docs.stripe.com/api/checkout/sessions/create>, <https://docs.stripe.com/api/checkout/sessions/object>,
<https://docs.stripe.com/api/payment_intents/object>, <https://docs.stripe.com/api/payment_intents/create>,
<https://docs.stripe.com/api/refunds/create>, <https://docs.stripe.com/api/idempotent_requests>,
<https://docs.stripe.com/api/versioning>, <https://docs.stripe.com/webhooks>, <https://docs.stripe.com/currencies>,
<https://docs.stripe.com/payments/checkout/save-during-payment>, <https://docs.stripe.com/payments/save-and-reuse>,
<https://docs.stripe.com/global>.

- Host `api.stripe.com` for both modes; the mode is the key: a `sk_live_`/`rk_live_` key in sandbox mode (or a test
  key in live mode) is refused. Auth `Authorization: Bearer {secret_key}`; every call sends `Stripe-Version:
  2026-12-16.endive` (option `api_version`). Bodies are form-encoded.
- Checkout `POST /v1/checkout/sessions`: `mode=payment`, line items (one line for the whole amount when the items
  don't add up to it), `metadata[egypay_reference]` on the session and its PaymentIntent, `client_reference_id`,
  `success_url` = return URL + `?session_id={CHECKOUT_SESSION_ID}`, `cancel_url` + `?cancelled=1`, `expires_at`
  (clamped to 30 minutes – 24 hours), `customer_email` or the saved Stripe customer, `locale`, `payment_method_types`
  from the requested methods, `payment_intent_data[capture_method]=manual` for authorise-only, `ui_mode=embedded_page`
  (option) returning `HostedSession` with the client secret; `adaptive_pricing[enabled]=false` with
  `adaptive_pricing=false`. `Idempotency-Key: egypay:{reference}:checkout`.
- Amounts: minor units, except zero-decimal currencies (JPY, KRW, …), ISK and UGX (sent ×100 as Stripe requires), and
  three-decimal currencies (BHD, JOD, KWD, OMR, TND: sent in thousandths, rounded to tens, only for an account in the
  UAE, `account_country=AE`).
- Inquiry `GET /v1/checkout/sessions/{id}` with `expand[]=payment_intent`, `payment_intent.latest_charge.balance_transaction`
  and `payment_intent.payment_method` (or `GET /v1/payment_intents/{id}` for off-session charges). Paid =
  `payment_status=paid` or PaymentIntent `succeeded`; `requires_capture` = authorised; session `expired` = expired;
  `canceled` = voided/cancelled. Amount = `amount_received` (or the session total); refunded = the charge's
  `amount_refunded`; settled = the balance transaction's `net`; customer paid = `presentment_details`; payer country =
  the card's `country`; saved card = the PaymentIntent's payment method when `setup_future_usage=off_session`.
- Refund `POST /v1/refunds {payment_intent, amount}` (`Idempotency-Key: egypay:{refund_reference}:refund`); void
  `POST /v1/payment_intents/{id}/cancel`; capture `POST /v1/payment_intents/{id}/capture {amount_to_capture}`; cancel an
  unpaid session `POST /v1/checkout/sessions/{id}/expire`.
- Saved cards: `POST /v1/payment_intents {amount, currency, customer, payment_method, off_session=true, confirm=true}`
  (`Idempotency-Key: egypay:{reference}:charge`). `requires_action` → `AwaitApproval`; `payment_intent.payment_failed`
  fails only these off-session charges (a Checkout customer may still retry on the page).
- Webhook: `Stripe-Signature: t={unix},v1={hex}[,v1=…]`, HMAC-SHA256 with the endpoint secret over `"{t}.{raw body}"`;
  any `v1` may match; several secrets (comma-separated `webhook_secret`) while rolling; 300 seconds tolerance in both
  directions. Thin events (`object: v2.core.event`) are refused, and so is an event whose `api_version` is from another
  release train than the pinned one (a payload shape the driver wasn't written for). Events: `checkout.session.completed`
  / `async_payment_succeeded` / `async_payment_failed` / `expired`, `payment_intent.succeeded` / `amount_capturable_updated`
  / `canceled` / `payment_failed`, `charge.refunded` and `refund.*` (settled by inquiry), `charge.dispute.*`
  (`PaymentDisputed`). The signature covers the outcome, so a paid session settles from the event; the card details,
  saved card and settled amount come from one best-effort inquiry afterwards.
- Signature proof: **reference-implementation** — the scheme follows the docs and Stripe's official PHP, Node and Go
  libraries' webhook verification; Stripe publishes no vector. `spec/vectors/egypay/signature/stripe.json` pins the
  signed string and covers tolerance in both directions, several `v1` values, rolled secrets, malformed headers and a
  flipped byte.
- Egypt: Stripe doesn't list Egypt among the countries where a business can open an account
  (<https://stripe.com/global>); the driver works for an account in any supported country.
- **Unconfirmed**:
  - Whether three-decimal amounts must be multiples of 10 for every three-decimal currency (the docs say so for some);
    the driver rounds them to tens.
  - Minimum amounts for currencies the docs don't list (EGP, SAR): the settlement currency's minimum applies and the
    driver declares none.

## PayPal — driver `paypal` (since 0.3.0, feature `paypal`)

Docs: <https://developer.paypal.com/docs/api/orders/v2/>, <https://developer.paypal.com/api/rest/reference/orders/v2/errors/>,
<https://developer.paypal.com/api/rest/authentication/>, <https://developer.paypal.com/api/rest/requests/>,
<https://developer.paypal.com/api/rest/webhooks/rest/>, <https://developer.paypal.com/docs/api/webhooks/v1/>,
<https://developer.paypal.com/docs/api/payments/v2/>, <https://developer.paypal.com/api/rest/reference/currency-codes/>.

- Hosts `api-m.paypal.com` (live) and `api-m.sandbox.paypal.com` (sandbox); `base_url` overrides. OAuth
  `POST /v1/oauth2/token` (client credentials, Basic auth); the token is cached per host and credentials until five
  minutes before it expires, and a 401 fetches a new one once.
- Checkout `POST /v2/checkout/orders {intent: CAPTURE|AUTHORIZE, purchase_units:[{reference_id, custom_id, invoice_id,
  amount{currency_code, value, breakdown}, items}], payment_source.paypal.experience_context{return_url, cancel_url,
  brand_name, locale, user_action: PAY_NOW}}` with `PayPal-Request-Id: egypay:{reference}:create` and `Prefer:
  return=representation`; the `payer-action` link is the redirect. `invoice_id` is the reference, so a resent create
  with a lost answer is refused as `DUPLICATE_INVOICE_ID`, which is treated as "may exist" (no failover).
- Amounts: decimal strings; HUF, JPY and TWD have no decimals (HUF and TWD charged in whole units). EGP is not a
  PayPal currency; the driver declares the 24 currencies PayPal lists.
- Inquiry `GET /v2/checkout/orders/{id}`: `COMPLETED` with a `COMPLETED` capture = paid; a `PENDING` capture = pending
  (its `status_details.reason` kept); `DECLINED`/`FAILED` capture = failed; `APPROVED` = pending with a completion
  step (capture); `VOIDED` = cancelled; `CREATED`/`PAYER_ACTION_REQUIRED` past `expires_in` (default 3 hours) =
  expired. Settled = the capture's `seller_receivable_breakdown.net_amount`; refunded = sum of completed refunds; payer
  country = `payer.address.country_code`.
- Completion: `POST /v2/checkout/orders/{id}/capture` with `PayPal-Request-Id: egypay:{reference}:complete`, once
  (see `docs/DESIGN.md`). `ORDER_ALREADY_CAPTURED` and other "already done" answers are read back by inquiry;
  `INSTRUMENT_DECLINED` and `PAYER_ACTION_REQUIRED` leave the order for the payer; `TRANSACTION_REFUSED` fails it.
- Refund `POST /v2/payments/captures/{capture_id}/refund {amount}` with `PayPal-Request-Id:
  egypay:{refund_reference}:refund`.
- Vault (option `vault=true`): `payment_source.paypal.attributes.vault.store_in_vault=ON_SUCCESS`; the vault id from
  the captured order is saved; charges use `payment_source.paypal.vault_id`. PayPal accounts registered in Egypt can't
  vault.
- Webhook: headers `PAYPAL-TRANSMISSION-ID`, `-TIME`, `-SIG`, `PAYPAL-CERT-URL`, `PAYPAL-AUTH-ALGO`
  (`SHA256withRSA`). The signed message is `"{transmission_id}|{transmission_time}|{webhook_id}|{crc32(raw body)}"`
  (CRC-32 as an unsigned decimal); the signature is RSA PKCS#1 v1.5 with SHA-256 by the certificate at `PAYPAL-CERT-URL`.
  Checks in order: headers present, algorithm, `webhook_id` configured, transmission time within `webhook_tolerance`
  (default 4 days, PayPal retries for 3), then either `verify=postback` (`POST /v1/notifications/verify-webhook-signature`
  with the raw event spliced in) or local verification: the certificate URL must be `https`, without port, query,
  fragment or credentials, on a host in `cert_hosts` (default `api.paypal.com` live, `api.sandbox.paypal.com` sandbox)
  and under `/v1/notifications/certs/CERT-…`; anything else is refused **without a fetch**. The certificate is fetched
  through the `KeyStore` (cached); a failed fetch answers 503. Sandbox simulator events signed for the literal webhook
  id `WEBHOOK_ID` are accepted only with `accept_simulator=true` in sandbox mode.
- Events: `PAYMENT.CAPTURE.COMPLETED` (paid; the capture's amount is signed), `PAYMENT.CAPTURE.DECLINED` / `DENIED`
  (failed), `PAYMENT.CAPTURE.PENDING`, `PAYMENT.CAPTURE.REFUNDED` and `PAYMENT.REFUND.*` (settled by inquiry),
  `CHECKOUT.ORDER.APPROVED` (triggers the capture), `PAYMENT.CAPTURE.REVERSED` and `CUSTOMER.DISPUTE.*`
  (`PaymentDisputed`).
- Signature proof: **self-consistent only** (with an independently made key) — PayPal publishes no vector, so `spec/vectors/egypay/signature/paypal.json` was signed
  with a self-signed certificate (`spec/fixtures/paypal/test-cert.pem`) made with openssl for the purpose; its private
  key was discarded. The cases cover the message format, CRC-32 values, tampered fields, the certificate-URL rules
  (which URLs may be fetched at all) and the window. The message format and algorithm match PayPal's webhook docs and
  PayPal's own verification sample code.
- Egypt: PayPal can't charge in EGP, and accounts registered in Egypt don't get advanced card fields or vaulting.
- **Unconfirmed**:
  - The certificate hosts: taken from PayPal's own verification code, not stated in the docs; configurable with
    `cert_hosts`.
  - Whether PayPal signs a retried delivery with a new transmission time (the default 4-day window works either way).
  - The `PAYMENT.CAPTURE.REVERSED` resource shape (read as a refund resource whose `up` link names the capture); the
    `CHECKOUT.ORDER.APPROVED` payload amounts are taken from a sample only and not used for settlement.
  - `CHECKOUT.PAYMENT-APPROVAL.REVERSED` is not handled specially (the order expires and reconciliation reads it).

## Not implemented as drivers

| Name | Why |
|---|---|
| ValU | No public merchant API. Reached through aggregators: Paymob (integration id, <https://docs.paymob.com/docs/valu>), Geidea, OPay (`VALU`), PayTabs, Amazon Payment Services. Modelled as `PaymentMethod::Valu`. |
| Aman | No public merchant API. Reached through PayTabs (<https://support.paytabs.com/en/support/solutions/articles/60000711434>), Fawaterak (`amanCode`), Paymob kiosk. Modelled as `PaymentMethod::Kiosk(KioskNetwork::Aman)`. |
| Masary | No public merchant API. Reached through Fawaterak (`masaryCode`) and Paymob kiosk. Modelled as `PaymentMethod::Kiosk(KioskNetwork::Masary)`. |
| Moyasar | Saudi gateway; no evidence it serves EGP merchants (<https://docs.moyasar.com/api/payments/01-create-payment>). Out of scope. |
| Easykash, Khazna | No official public merchant API documentation found. |
| Bank MPGS checkouts (NBE, QNB, Banque Misr) | Mastercard Gateway; each bank issues its own host and credentials. Use a custom driver via `Egypay::extend`. |

## Checked for 0.2, not shipped

| Item | Finding | Status |
|---|---|---|
| Tap Payments | Public docs (<https://developers.tap.company/docs/webhook>) describe a `hashstring` webhook header, an HMAC-SHA256 over `x_id…x_amount…x_currency…x_status…x_created…` with the secret key. Tap's official plugins compute a hash for checkout requests and a legacy redirect hash, but none of them verifies the v2 webhook header, so the documented scheme could not be confirmed against Tap's own code. | not shipped |
| MyFatoorah | The official PHP SDK reproduces the v2 webhook signature, but the signed fields don't include the amount, so settlement relies on an inquiry. | shipped in 0.2.1 (driver `myfatoorah`) |
| Shakeout | No public developer documentation could be reached. | not possible |
| Fawaterak v3 | Only an OpenAPI description, no official implementation; the v3 webhook signs neither the status nor the amount (except the refund hook). The v2 driver stays; it settles by inquiry. | not shipped |
| Saved-card charges on real gateways | Kashier documents tokenization and a signed saved-card charge (the official PHP cipher reproduces it); other gateways' tokenization is undocumented or partial. 0.2 ships the storage, the `Gateway::charge_saved_card` hook and the fake. | Kashier shipped in 0.2.1 |
| Payouts (disbursements) | Kashier documents a payout API but no signing code; Paymob's payout HMAC construction is undocumented; Fawry and OPay publish no merchant payout API. 0.2 ships the `PayoutGateway` trait, the `payment_payouts` table and `FakePayouts`. | interface only |
