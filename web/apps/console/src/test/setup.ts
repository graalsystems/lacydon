// SPDX-License-Identifier: Apache-2.0
// Vitest setup (jsdom). The @testing-library/jest-dom matchers are not used: native assertions.
//
// `globals: true` is not enabled in vitest.config.ts: the automatic cleanup of
// @testing-library/react therefore does not hook itself up, and two tests in a row would render
// their components in the SAME document ("Found multiple elements…"). We hook it up here.
import { cleanup } from '@testing-library/react';
import { afterEach } from 'vitest';

afterEach(cleanup);
