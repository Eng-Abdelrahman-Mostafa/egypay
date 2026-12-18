use laravel::db::Transaction;

/// 0.3: the routing decision on intents, the base amount, quote and settlement of an attempt,
/// the completion claim, the base share of refunds, and the provider customer of saved cards.
pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .alter("payment_intents", |table| {
            // The routing plan (rules, matched route, constraints, trace) taken at creation.
            table.text("routing_decision").nullable();
            table.string("rules_hash").length(64).nullable();
            // The resolved customer country.
            table.string("country").length(2).nullable();
            // The routing context, redacted.
            table.text("context").nullable();
        })
        .await?;
    tx.schema()
        .alter("payment_transactions", |table| {
            // The locked quote the presentment amount came from.
            table.big_integer("fx_quote_id").nullable();
            // The intent's amount this attempt collects, in the intent's currency.
            table.big_integer("base_amount_minor").nullable();
            table.string("base_currency").length(3).nullable();
            // The route rule that chose this gateway.
            table.string("routing_rule").length(64).nullable();
            // What the merchant receives, as the provider reported it.
            table.big_integer("settled_minor").nullable();
            table.string("settled_currency").length(3).nullable();
            // The country of the card or account that paid, as the provider reported it.
            table.string("payer_country").length(2).nullable();
            // What the customer paid in their own currency, when the provider converted.
            table.big_integer("customer_paid_minor").nullable();
            table.string("customer_paid_currency").length(3).nullable();
            // Claimed before the merchant completes a payer-approved payment (PayPal capture).
            table.timestamp("completion_requested_at").nullable();
        })
        .await?;
    tx.schema()
        .alter("payment_refunds", |table| {
            // The refund's share of the intent amount, for refunds asked in the base currency.
            table.big_integer("base_amount_minor").nullable();
        })
        .await?;
    tx.schema()
        .alter("payment_saved_cards", |table| {
            // The provider's customer the instrument belongs to (Stripe `cus_…`).
            table.string("provider_customer").length(191).nullable();
            table.string("kind").length(16).default("card");
        })
        .await
}
