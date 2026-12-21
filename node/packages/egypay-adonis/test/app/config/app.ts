import { defineConfig } from '@adonisjs/core/http';

export const appKey = 'test-app-key-0123456789abcdefghij';

export const http = defineConfig({
  generateRequestId: true,
  allowMethodSpoofing: false,
  useAsyncLocalStorage: false,
  cookie: {},
});
