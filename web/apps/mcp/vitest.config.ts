// SPDX-License-Identifier: Apache-2.0
import { defineConfig } from 'vitest/config';

export default defineConfig({
  test: {
    environment: 'node',
    include: ['test/**/*.test.ts'],
    // Les tests exercent un vrai serveur MCP sur un transport en mémoire : laisser de la marge.
    testTimeout: 20_000,
  },
});
