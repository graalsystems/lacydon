// SPDX-License-Identifier: Apache-2.0
import { main } from './cli.ts';
import { processContext } from './context.ts';

/** Point d'entrée du binaire `graal` (dist/graal.mjs). Le code de sortie est celui de `main`. */
process.exitCode = await main(process.argv.slice(2), processContext());
