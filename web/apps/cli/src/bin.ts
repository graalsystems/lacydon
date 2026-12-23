// SPDX-License-Identifier: Apache-2.0
import { main } from './cli.ts';
import { processContext } from './context.ts';

/** Entry point of the `graal` binary (dist/graal.mjs). The exit code is that of `main`. */
process.exitCode = await main(process.argv.slice(2), processContext());
