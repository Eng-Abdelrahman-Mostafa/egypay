package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.json.Json;

/**
 * Queues webhook processing (EGYPAY_WEBHOOK_QUEUE); the worker runs {@link ProcessWebhook#run} in
 * the job's tenant.
 */
@FunctionalInterface
public interface JobDispatcher {
  void dispatchWebhook(Ctx ctx, ProcessWebhook job, String queue);

  /** The queued processing of a stored webhook receipt. */
  record ProcessWebhook(long receiptId, String tenantId) {
    /** The job as JSON. */
    public Json.Obj toJson() {
      return Json.obj("receipt_id", receiptId, "tenant_id", tenantId);
    }

    /** The job from its JSON. */
    public static ProcessWebhook fromJson(Json.Obj value) {
      return new ProcessWebhook(
          ((Json.Num) value.get("receipt_id")).asLong().orElseThrow(),
          value.string("tenant_id", ""));
    }

    /** Process the receipt with e. */
    public void run(Egypay e, Ctx ctx) {
      e.payments()
          .scope(Tenancy.scopeOfOwner(tenantId))
          .processReceipt(receiptId, Tenancy.withTenant(ctx, tenantId));
    }
  }
}
