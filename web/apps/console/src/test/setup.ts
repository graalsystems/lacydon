// SPDX-License-Identifier: Apache-2.0
// Setup Vitest (jsdom). Les matchers @testing-library/jest-dom ne sont pas utilisés : assertions natives.
//
// `globals: true` n'est pas activé dans vitest.config.ts : le nettoyage automatique de
// @testing-library/react ne se branche donc pas tout seul, et deux tests de suite rendraient
// leurs composants dans le MÊME document (« Found multiple elements… »). On le branche ici.
import { cleanup } from '@testing-library/react';
import { afterEach } from 'vitest';

afterEach(cleanup);
