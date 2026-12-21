import { defineConfig } from 'vitest/config';

export default defineConfig({
  test: {
    include: ['test/**/*.test.ts'],
    exclude: ['**/._*', '**/node_modules/**', 'dist/**'],
    testTimeout: 60_000,
    hookTimeout: 120_000,
    // Threads: forks give the worker an IPC channel, and Adonis reports its routes file over it.
    pool: 'threads',
  },
});
