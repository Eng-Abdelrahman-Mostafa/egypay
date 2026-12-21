// The test application's adonisrc: the core, Lucid and egypay providers, the routes and kernel
// preloads and egypay's Ace commands.
import { defineConfig } from '@adonisjs/core/app';

export default defineConfig({
  commands: [() => import('@adonisjs/core/commands'), () => import('../../src/commands/main.js')],
  providers: [
    () => import('@adonisjs/core/providers/app_provider'),
    () => import('@adonisjs/lucid/database_provider'),
    () => import('../../src/providers/egypay_provider.js'),
  ],
  preloads: [() => import('./start/kernel.js'), () => import('./start/routes.js'), () => import('./start/events.js')],
});
