package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.AmountPolicy;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.store.Source;

/** A reported status change, from a webhook, an inquiry, an operation or a person. */
public final class Update {
  public Status status;
  public String rawStatus;
  public Money amount;
  public Money refunded;
  public String providerReference;
  public String transactionId;
  public Method method;
  public Object payload;
  public Source source;
  public String note;
  public AmountPolicy policy = AmountPolicy.EXACT;
  public CardToken card;
  public String payerCountry;
  public Money settled;
  public Money customerPaid;

  public Update(Status status, Source source) {
    this.status = status;
    this.source = source;
  }

  /** The update an inquiry reports. */
  public static Update fromInquiry(Inquiry inquiry) {
    Update u = new Update(inquiry.status(), Source.INQUIRY);
    u.rawStatus = inquiry.rawStatus();
    u.amount = inquiry.amount();
    u.refunded = inquiry.refunded();
    u.providerReference = inquiry.providerReference();
    u.transactionId = inquiry.transactionId();
    u.method = inquiry.method();
    u.payload = inquiry.raw();
    u.card = inquiry.card();
    u.payerCountry = inquiry.payerCountry();
    u.settled = inquiry.settled();
    u.customerPaid = inquiry.customerPaid();
    return u;
  }

  /**
   * The update a webhook reports. A refund or void event's amount is the refund's, not the
   * payment's, so it is checked only for payment events.
   */
  public static Update fromWebhook(WebhookEvent event) {
    Update u = new Update(event.status(), Source.WEBHOOK);
    u.rawStatus = event.rawStatus();
    u.providerReference = event.providerReference();
    u.transactionId = event.transactionId();
    u.method = event.method();
    u.payload = event.raw();
    u.payerCountry = event.payerCountry();
    if ("payment".equals(event.kind())) {
      u.amount = event.amount();
      u.card = event.card();
    }
    return u;
  }
}
