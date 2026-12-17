# Provider notes

Every driver in this crate is coded against the provider's published documentation or the
provider's own official SDK/plugin code. This file records, per provider, what was verified and
where, which defaults are inferred, and how strongly each signature algorithm is proven by the
test suite.

Signature proof levels used below:

- **Known-answer**: the test suite checks the algorithm against a vector published by the provider
  (docs or official SDK). A typo in the field order or encoding fails the test.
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
  `source_data.*` keys). Booleans as `true`/`false`; `null` as empty (**not documented** — verify in the sandbox).
  Covers amount + status → no extra inquiry. `order.merchant_order_id` is **not** signed, so egypay locates the
  payment by the signed `order.id` (stored as the provider reference at checkout) and never by the merchant reference.
- Legacy Accept (`paymob_legacy`): `POST /api/auth/tokens` → `POST /api/ecommerce/orders` → `POST /api/acceptance/payment_keys`
  → card iframe `https://accept.paymob.com/api/acceptance/iframes/{iframe_id}?payment_token={token}`; wallet
  `POST /api/acceptance/payments/pay` `{source:{identifier: phone, subtype:"WALLET"}, payment_token}` → `redirect_url`;
  kiosk `{source:{identifier:"AGGREGATOR", subtype:"AGGREGATOR"}}` → `data.bill_reference`. The plugin used the old host
  `accept.paymobsolutions.com`; we default to `accept.paymob.com` (the auth endpoint is confirmed there).
- Methods: cards, wallets (Vodafone Cash, Orange Cash, e& money, WE Pay), kiosk, Apple Pay (live only), bank
  installments, BNPL (valU, Sympl, Souhoola, Halan). Refunds work for everything except kiosk.
- Signature proof: **reference-implementation** — the docs publish the concatenated test string
  (`1000002024-06-13T11:33:44.592345EGPfalsefalse1920364654097558truefalsefalsefalsetruefalse217503754302852false2346MasterCardcardtrue`)
  but not the secret; the tests assert our concatenation equals that string exactly.

## Fawry (FawryPay) — driver `fawry`

The live developer portal (`developer.fawrystaging.com`) did not respond during research; the API was taken from
archived copies of Fawry's official pages (Dec 2023 and 2021):
<https://web.archive.org/web/20231211045832/https://developer.fawrystaging.com/docs/server-apis/create-payment-refno-apis>,
`…/docs/server-apis/mobile-wallet-payment`, `…/refund-issue-api`, `…/cancel-payment-api`, `…/create-payment-card-apis`,
`…/create-payment-valu-apis`, `…/docs/express-checkout/payment-notifications/server-notification-v2`,
`…/get-payment-status-v2`, `…/fawrypay-hosted-checkout`, and the live checkout script
<https://atfawry.fawrystaging.com/atfawry/plugin/assets/payments/js/fawrypay-payments.js>.

- Hosts: staging `https://atfawry.fawrystaging.com`, live `https://www.atfawry.com`. All signatures are plain
  `hex(SHA256(concat + secureKey))` (not HMAC). Amounts are decimal strings with 2 decimals.
- Charge `POST /ECommerceWeb/Fawry/payments/charge`:
  - `PayAtFawry` (reference code): `merchantCode + merchantRefNum + customerProfileId + paymentMethod + amount + secureKey`
    → `referenceNumber`, `expirationTime`.
  - `MWALLET` request-to-pay: `… + amount + debitMobileWalletNo + secureKey` (QR variant returns `walletQr`).
  - `VALU`: `… + amount + valuCustomerCode + secureKey`.
- Hosted checkout (cards and everything else): `POST /fawrypay-api/api/payments/init` with a chargeRequest signed
  `merchantCode + merchantRefNum + customerProfileId + returnUrl + (itemId + quantity + price("10.00")) per item sorted by itemId + secureKey`,
  response = payment id or URL, customer sent to `/atfawry/plugin/?payment-id={id}&locale=…&mode=SEPARATED`.
  The server-side use of `/payments/init` is inferred from the official script (path configurable).
- Status `GET /ECommerceWeb/Fawry/payments/status/v2?merchantCode&merchantRefNumber&signature`,
  signature `sha256(merchantCode + merchantRefNumber + secureKey)`.
- Refund `POST /ECommerceWeb/Fawry/payments/refund` `{merchantCode, referenceNumber, refundAmount, reason, signature}`,
  signature `merchantCode + referenceNumber + refundAmount(2dp) + reason + secureKey`.
- Cancel unpaid reference `POST /ECommerceWeb/api/orders/cancel-unpaid-order` `{merchantAccount, orderRefNo, lang, signature}`;
  the docs' table and samples disagree on the order — we follow the samples (`merchantAccount + orderRefNo + lang + secureKey`).
- Server notification V2: `messageSignature = sha256(fawryRefNumber + merchantRefNumber + paymentAmount(2dp) +
  orderAmount(2dp) + orderStatus + paymentMethod + paymentRefrenceNumber + secureKey)`; statuses `New`, `PAID`,
  `CANCELED`, `DELIVERED`, `REFUNDED`, `EXPIRED`, `PARTIAL_REFUNDED`, `FAILED` (matched case-insensitively).
  Covers amount + status.
- Signature proof: **reference-implementation** (strings asserted literally). Verify against staging before go-live.

## Kashier — driver `kashier`

Docs: <https://developers.kashier.io/llms.txt>, <https://developers.kashier.io/openapi.yaml>,
<https://developers.kashier.io/docs/accept-payments/payment-sessions.md>, <https://developers.kashier.io/docs/direct-api/hashing.md>,
<https://developers.kashier.io/docs/webhooks.md>, <https://developers.kashier.io/docs/webhooks/payloads.md>,
<https://developers.kashier.io/docs/accept-payments/refunds.md>, <https://developers.kashier.io/docs/accept-payments/order-reconciliation.md>.

- Hosts: `test-api.kashier.io` / `api.kashier.io`, `test-fep.kashier.io` / `fep.kashier.io`.
- Keys: Payment API key (`api-key` header; signs and verifies every Kashier signature), secret key
  (`Authorization` header, raw), merchant id.
- Payment sessions `POST /v3/payment/sessions` (`amount` decimal string, `order`, `merchantId`, `merchantRedirect`,
  `serverWebhook`, `expireAt`, `maxFailureAttempts`, `type:"one-time"`, `display`, `customer`, `allowedMethods`
  e.g. `card,wallet,bank_installments,bnpl`) → `_id`, `sessionUrl`. Verify `GET /v3/payment/sessions/{id}/payment`.
- Refund / void `PUT https://fep…/v3/orders/{kashierOrderId}` `{apiOperation: REFUND|VOID, reason, transaction:{amount?, targetTransactionId}}`.
- Webhook `x-kashier-signature = hex(HMAC_SHA256(apiKey, sorted(data.signatureKeys) as key=rfc3986(value) joined by &))`.
  Outcome from `data.status` (`SUCCESS|FAILURE|PENDING`). Covers amount + status only when `signatureKeys` lists them:
  egypay rejects a webhook whose `signatureKeys` leaves out `merchantOrderId`, `kashierOrderId`, `amount`, `currency`
  or `status`.
  The HMAC is keyed with the *Payment API key*, as the docs say.
- Redirect signature: HMAC-SHA256 with the API key over
  `paymentStatus=…&cardDataToken=…&maskedCard=…&merchantOrderId=…&orderId=…&cardBrand=…&orderReference=…&transactionId=…&amount=…&currency=…`
  (`null` for missing).
- Order hash: `hex(HMAC_SHA256(apiKey, "/?payment={mid}.{order}.{amount}.{currency}"))`.
- Signature proof: **known-answer** — both official vectors (key `11111`):
  order hash `/?payment=mid-0-1.99.20.EGP` → `606a8a1307d64caf4e2e9bb724738f115a8972c27eccb2a8acd9194c357e4bec`,
  webhook string → `9610477b2255b2a8ef84fd89adfaa5f1305ff9c20324205851890f1ea03109f4`.

---

## Geidea (Egypt) — driver `geidea`

Docs: <https://docs.geidea.net/docs/geidea-checkout-v2>, <https://docs.geidea.net/reference/create-session-v2>,
<https://docs.geidea.net/docs/sample-callback-responses>, <https://docs.geidea.net/reference/get-order-by-id-1>,
<https://docs.geidea.net/reference/refund-1-1>, <https://docs.geidea.net/docs/refund-2>,
<https://docs.geidea.net/reference/void-payment-1>, <https://docs.geidea.net/reference/cancel-order-2>,
<https://docs.geidea.net/docs/api-response-codes-and-messages.md>.
Official plugins used for algorithms: <https://github.com/GeideaSolutions/WooCommerce-Geidea-Payment>
(`functions/ReturnHandler.php`), <https://github.com/GeideaSolutions/Opencart-Geidea-Plugin>.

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
  configurable; void `POST /pgw/api/v3/direct/void` (pre-authorised only); cancel `POST /pgw/api/v1/direct/cancel`.
- Methods (enabled in the merchant portal, not per request): cards, Meeza (incl. QR), ValU, Souhoola,
  bank installments, Apple Pay.
- Signature proof: **reference-implementation** (string to sign asserted literally).

## PaySky (OMNI gateway, PayForm Plus "Lightbox") — driver `paysky`

Docs: <https://paysky.io/docs/paysky-omni-gateway-payform-plus-integration-guide/>,
<https://paysky.io/docs/paysky-omni-gateway/> (notification services).

- Lightbox script: test `https://grey.paysky.io:9006/invchost/JS/LightBox.js`, live
  `https://cube.paysky.io:6006/js/LightBox.js`. There is no server-side "create" call: the driver returns a
  `Lightbox` action with `MID`, `TID`, `AmountTrxn` (**piasters**), `MerchantReference`, `TrxDateTime`
  (`yyyyMMddHHmm`) and `SecureHash` for the frontend.
- SecureHash: sort the fields by name, join `key=value` with `&`, `UPPER(hex(HMAC_SHA256(hex_decode(secretKey), msg)))`.
  Request fields: `Amount`, `DateTimeLocalTrxn`, `MerchantId`, `MerchantReference`, `TerminalId`.
- Server notification (POST): hash fields `Amount`, `Currency`, `DateTimeLocalTrxn`, `MerchantId`, `TerminalId`;
  `ActionCode == "00"` approved; `TxnType` 1 sale, 2 refund, 3 void sale, 4 void refund. The ack body must be
  `{"Message":"Success","Success":true}`. The signature does **not** cover `ActionCode` or `MerchantReference`,
  so the pipeline confirms with an inquiry before settling.
- Inquiry: `POST https://cube.paysky.io/cube/paylink.svc/api/FilterTransactions` (test `grey.paysky.io`),
  hash over `DateTimeLocalTrxn`, `MerchantId`, `TerminalId`.
- Refund / void: **no public API** → the driver returns `Error::Unsupported`.
- Signature proof: **known-answer** — official vector from the notification guide:
  key `34376635346431302D353564662D346334652D623965302D656239653030306637323161`,
  message `Amount=100&Currency=818&DateTimeLocalTrxn=20180311035022&MerchantId=45374&TerminalId=84949616`,
  result `395A323FD7A67A7CEF2C056CF2C56262AE0EE0D2A0C0302AD129439CB6CF9DF9`.

## OPay Egypt (Cashier / Express checkout) — driver `opay`

Docs: <https://doc.opaycheckout.com/cashier-create.html>, <https://doc.opaycheckout.com/api-signature.html>,
<https://doc.opaycheckout.com/query-payment-status.html>, <https://doc.opaycheckout.com/payment-refund.html>,
<https://doc.opaycheckout.com/payment-notifications-callbacks.html>, <https://doc.opaycheckout.com/callback-signature.html>,
<https://doc.opaycheckout.com/regional-payment-methods.html>. Official SDK used for algorithms:
<https://github.com/opay-services/opay-sdk-golang> (`sdk/ips/define.go`, `util/signature.go`).

- Hosts: sandbox `https://sandboxapi.opaycheckout.com`, live `https://api.opaycheckout.com` (both from the
  Egypt docs; `testapi.`/`liveapi.` appear in older material — configurable).
- Create: `POST /api/v1/international/cashier/create`, headers `Authorization: Bearer {publicKey}`,
  `MerchantId`; amount `{total (piasters), currency}`; response `data.cashierUrl`.
- Signed calls (status, refund): `Authorization: Bearer hex(HMAC_SHA512(secretKey, body))`, the exact bytes sent.
- Status `POST /api/v1/international/cashier/status` → `INITIAL`, `PENDING`, `SUCCESS`, `FAIL`, `CLOSE`.
- Refund `POST /api/v1/international/payment/refund/create` (path configurable; samples on the same page use
  `/transaction/refund`).
- Callback: `{payload:{...}, sha512, type}`; verification
  `hex(HMAC_SHA3_512(secretKey, '{Amount:"…",Currency:"…",Reference:"…",Refunded:t|f,Status:"…",Timestamp:"…",Token:"…",TransactionID:"…"}'))`.
  Covers amount + status. OPay retries for 72 hours until a 2xx.
- Egypt `payMethod`: `BankCard`, `ReferenceCode`, `Shahry`, `VALU`, `MWALLET`, `BankInstallment`, `VodafoneCash`.
- Signature proof: **reference-implementation**.

## Fawaterak — driver `fawaterak`

Docs: <https://fawaterak-api.readme.io/llms.txt>, <https://fawaterak-api.readme.io/reference/inetail-payment-1.md>,
<https://fawaterak-api.readme.io/reference/web-hook.md>.

- Hosts: staging `https://staging.fawaterk.com` (docs), production `https://app.fawaterk.com` (seen in third-party
  integrations; **not on the docs page**, unconfirmed) — configurable.
- Auth `Authorization: Bearer {apiKey}`. Methods `GET /api/v2/getPaymentmethods`; pay `POST /api/v2/invoiceInitPay`
  (`cartTotal` in major units); lookup `GET /api/v2/getInvoiceData/{invoice_id}`.
- `payment_data` returns `redirectTo` (card / wallet), `fawryCode` + `expireDate`, `meezaReference` + `meezaQrCode`,
  `amanCode`, or `masaryCode` → mapped to `Redirect` or `ReferenceCode` actions.
- Webhook `hashKey = hex(HMAC_SHA256(vendorKey, "InvoiceId={invoice_id}&InvoiceKey={invoice_key}&PaymentMethod={payment_method}"))`;
  cancel/expiry webhooks sign `referenceId={referenceId}&PaymentMethod={paymentMethod}`. The hash covers
  **neither the status nor the amount** → the pipeline always confirms with `getInvoiceData` before settling.
  Failed/refund webhooks carry no documented hash → rejected (fail closed).
- Refund / void: no public API → `Error::Unsupported`.
- Signature proof: **reference-implementation** (string to sign asserted literally, as composed in the docs'
  webhook page; no published vector).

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
- Aman (Egypt only, reference payable within 24 h, no refunds) and ValU are reachable as PayTabs methods.
- Signature proof: **reference-implementation**.

## Not implemented as drivers

| Name | Why |
|---|---|
| ValU | No public merchant API. Reached through aggregators: Paymob (integration id, <https://docs.paymob.com/docs/valu>), Geidea, OPay (`VALU`), PayTabs, Amazon Payment Services. Modelled as `PaymentMethod::Valu`. |
| Aman | No public merchant API. Reached through PayTabs (<https://support.paytabs.com/en/support/solutions/articles/60000711434>), Fawaterak (`amanCode`), Paymob kiosk. Modelled as `PaymentMethod::Kiosk(KioskNetwork::Aman)`. |
| Masary | No public merchant API. Reached through Fawaterak (`masaryCode`) and Paymob kiosk. Modelled as `PaymentMethod::Kiosk(KioskNetwork::Masary)`. |
| Moyasar | Saudi gateway; no evidence it serves EGP merchants (<https://docs.moyasar.com/api/payments/01-create-payment>). Out of scope. |
| Easykash, Khazna | No official public merchant API documentation found. |
| Bank MPGS checkouts (NBE, QNB, Banque Misr) | Mastercard Gateway; each bank issues its own host and credentials. Use a custom driver via `Egypay::extend`. |
