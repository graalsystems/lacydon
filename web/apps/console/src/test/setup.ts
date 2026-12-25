// SPDX-License-Identifier: Apache-2.0
// Vitest setup (jsdom). The @testing-library/jest-dom matchers are not used: native assertions.
//
// `globals: true` is not enabled in vitest.config.ts: the automatic cleanup of
// @testing-library/react therefore does not hook itself up, and two tests in a row would render
// their components in the SAME document ("Found multiple elements…"). We hook it up here.
import { cleanup, configure } from '@testing-library/react';
import { afterEach } from 'vitest';

afterEach(cleanup);

// The default second is a deadline that a loaded CI exceeds as soon as a screen chains three requests
// (`/me`, `/permissions`, its data): same reason as `expect.timeout` in playwright.config.ts. A test that
// passes is not slower, one that fails says so later.
configure({ asyncUtilTimeout: 10_000 });
