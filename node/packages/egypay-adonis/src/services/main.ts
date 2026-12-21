/** The application's egypay manager (`import egypay from '@eng-abdelrahman-mostafa/egypay-adonis/services/main'`). */
import app from '@adonisjs/core/services/app';
import type { Egypay } from '@eng-abdelrahman-mostafa/egypay';
import '../types.js';

let egypay: Egypay;

await app.booted(async () => {
  egypay = await app.container.make('egypay');
});

export { egypay as default };
