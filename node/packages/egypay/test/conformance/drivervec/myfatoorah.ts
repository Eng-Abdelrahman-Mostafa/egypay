// The myfatoorah driver's signature and status_map functions for the vector runner.
import { invoiceInquiry, webhookSignature, webhookSignatureString } from '../../../src/drivers/myfatoorah.js';
import { JsonNumber, type PaymentRef } from '../../../src/gateway/index.js';
import { money, registerFuncs, str } from '../vectors.js';

registerFuncs('signature.myfatoorah', {
  webhook_signature: (input) => {
    const n = input.code;
    const code = n instanceof JsonNumber ? n.toBigInt() : undefined;
    if (code === undefined || code > 2n ** 63n - 1n || code < -(2n ** 63n)) {
      throw new Error('`input.code` must be an integer');
    }
    const data = input.data;
    const out: Record<string, string | null> = { message: webhookSignatureString(code, data) ?? null };
    if (typeof input.key === 'string') out.signature = webhookSignature(input.key, code, data) ?? null;
    return out;
  },
});

registerFuncs('status_map.myfatoorah', {
  invoice_inquiry: (input) => {
    const payment: PaymentRef = {
      reference: str(input, 'reference'),
      provider_reference: typeof input.provider_reference === 'string' ? input.provider_reference : null,
      transaction_id: null,
      amount: money(input.amount),
      save_card_for: null,
    };
    const inquiry = invoiceInquiry('myfatoorah', input.invoice, payment);
    return { status: inquiry.status, raw: inquiry.raw_status };
  },
});
