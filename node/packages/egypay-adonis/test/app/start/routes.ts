import router from '@adonisjs/core/services/router';
import { newCheckoutRequest } from '@eng-abdelrahman-mostafa/egypay';
import egypay from '../../../src/services/main.js';
import { registerEgypayRoutes } from '../../../src/index.js';

// The application's own route: start a checkout through the injected egypay service.
router.post('/checkout', async ({ request }) => {
  const minor = BigInt(String(request.input('amount_minor')));
  const started = await egypay.payments().checkout('', newCheckoutRequest({ minor, currency: 'EGP' }));
  return { reference: started.payment.reference, status: started.payment.status };
});

// The same routes mounted a second time at another path.
registerEgypayRoutes(router, { prefix: 'shop/pay', as: 'shop.pay', adminRoutes: false });
