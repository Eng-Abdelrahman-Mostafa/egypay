import { defineConfig } from '../../../src/index.js';

/** egypay reads its gateways from the EGYPAY_* variables; tables on Lucid's default connection. */
export default defineConfig({
  database: {},
  routes: {
    admin: {
      // A stand-in for a real permission check (bouncer, an auth guard…).
      authorize: (ctx) => (ctx.request.header('x-admin-token') === 'let-me-in' ? 'admin@shop.test' : null),
    },
  },
});
