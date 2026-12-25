// SPDX-License-Identifier: Apache-2.0
import type { ConsoleModule } from './types';

/**
 * The modules built into this console: none. A build with `GRAAL_CONSOLE_MODULES` replaces this FILE
 * by that one (`modules.config.ts`): import it as `@/modules/installed`, never by a relative path.
 */
export const installedModules: readonly ConsoleModule[] = [];
