// SPDX-License-Identifier: Apache-2.0
import { defineConfig } from 'vitest/config';

export default defineConfig({
  test: {
    environment: 'node',
    include: ['test/**/*.test.ts'],
    // The tests exercise a real MCP server over an in-memory transport: leave some margin.
    testTimeout: 20_000,
  },
});
