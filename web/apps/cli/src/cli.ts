// SPDX-License-Identifier: Apache-2.0
import { parseArgs, type ParseArgsConfig } from 'node:util';
import { kdestroy, kinit, login, logout, whoami } from './commands.ts';
import type { Context } from './context.ts';
import { CliError, EXIT, type ExitCode } from './errors.ts';

export const VERSION = '0.1.0';

export const HELP = `graal ${VERSION} — Kerberos tickets of the managed KDC of your graal tenant, by your SSO.

Usage:
  graal login --url <console> --tenant <id> [--realm <realm>] [--oidc-url <keycloak>] [--no-browser]
  graal kinit [--cache <ccache>] [--kinit <path>] [--no-pkinit-check]
  graal kdestroy [--cache <ccache>] [--kinit <path>]
  graal whoami [--json]
  graal logout [--no-revoke]

Commands:
  login     Sign in by the device flow (client graal-cli): open the address shown, enter the code,
            approve. The session (refresh token included) is kept in
            $XDG_CONFIG_HOME/graal/session.json, mode 0600.
  kinit     Get a TGT of 8 hours at most: a P-256 key generated in memory, a 5-minute certificate
            signed by graal, then the MIT kinit of this workstation (MIT Kerberos 1.13 or later, with
            PKINIT). Prints the KRB5_CONFIG and KRB5CCNAME to export: eval "$(graal kinit)".
  kdestroy  Destroy the tickets of the cache (default: $KRB5CCNAME, else FILE:/tmp/krb5cc_<uid>).
  whoami    Who is signed in, on which tenant (never a token).
  logout    Revoke the session at the identity provider and remove it from this workstation.

Options:
  --url <console>      Address of the console (https://app.example.com) or of the API (…/api/v1).
                       Env: GRAAL_URL.
  --tenant <id>        Identifier of the tenant. Env: GRAAL_TENANT.
  --realm <realm>      Keycloak realm of the tenant (default: looked up from the tenant).
  --oidc-url <url>     Keycloak of graal (default: read from the console's env.js). Env: GRAAL_OIDC_URL.
  --no-browser         Do not open a browser, only print the address and the code.
  --cache <ccache>     Credential cache (FILE:/path, or an absolute path).
  --kinit <path>       Absolute path of the MIT kinit (klist and kdestroy are taken next to it).
  --no-pkinit-check    Do not look for the PKINIT plugin of MIT Kerberos before kinit.
  -h, --help           This help.   --version   The version.

Exit codes:
  0 ok · 1 unexpected error · 2 usage · 3 not signed in or session expired (graal login)
  4 refused by graal (400, 403, 404, 409) · 5 turned off on this graal (501)
  6 MIT Kerberos with PKINIT missing or unsupported · 7 kinit or kdestroy failed
  8 network error or graal unavailable

Not supported in this version: Heimdal (the Kerberos of macOS) and native Windows.
`;

const COMMANDS = {
  login: {
    url: { type: 'string' },
    tenant: { type: 'string' },
    realm: { type: 'string' },
    'oidc-url': { type: 'string' },
    'client-id': { type: 'string' },
    'no-browser': { type: 'boolean' },
  },
  kinit: { cache: { type: 'string' }, kinit: { type: 'string' }, 'no-pkinit-check': { type: 'boolean' } },
  kdestroy: { cache: { type: 'string' }, kinit: { type: 'string' } },
  whoami: { json: { type: 'boolean' } },
  logout: { 'no-revoke': { type: 'boolean' } },
} satisfies Record<string, NonNullable<ParseArgsConfig['options']>>;

type Command = keyof typeof COMMANDS;

const isCommand = (value: string | undefined): value is Command => value !== undefined && value in COMMANDS;

/** Lance une commande et rend son code de sortie ; ne lève jamais. */
export async function main(argv: readonly string[], ctx: Context): Promise<ExitCode> {
  const [name, ...rest] = argv;
  if (name === undefined || name === '-h' || name === '--help' || name === 'help') {
    (name === undefined ? ctx.err : ctx.out)(HELP);
    return name === undefined ? EXIT.usage : EXIT.ok;
  }
  if (name === '--version' || name === 'version') {
    ctx.out(`${VERSION}\n`);
    return EXIT.ok;
  }
  if (!isCommand(name)) {
    ctx.err(`graal: unknown command "${name}". See graal --help.\n`);
    return EXIT.usage;
  }
  if (ctx.env['GRAAL_CLI_INSECURE_HTTP'] === '1') {
    ctx.err(
      'graal: WARNING GRAAL_CLI_INSECURE_HTTP=1: tokens may travel over plain http (test benches only).\n',
    );
  }
  let values: Record<string, string | boolean | undefined>;
  try {
    const parsed = parseArgs({
      args: [...rest],
      options: { ...COMMANDS[name], help: { type: 'boolean', short: 'h' } },
      allowPositionals: false,
      strict: true,
    });
    values = parsed.values as Record<string, string | boolean | undefined>;
  } catch (error) {
    ctx.err(`graal ${name}: ${error instanceof Error ? error.message : String(error)}\nSee graal --help.\n`);
    return EXIT.usage;
  }
  if (values['help']) {
    ctx.out(HELP);
    return EXIT.ok;
  }
  const s = (key: string) => {
    const value = values[key];
    return typeof value === 'string' ? value : undefined;
  };
  try {
    switch (name) {
      case 'login': {
        const options: Parameters<typeof login>[1] = { browser: !values['no-browser'] };
        const url = s('url');
        const tenant = s('tenant');
        const realm = s('realm');
        const oidcUrl = s('oidc-url');
        const clientId = s('client-id');
        if (url) options.url = url;
        if (tenant) options.tenant = tenant;
        if (realm) options.realm = realm;
        if (oidcUrl) options.oidcUrl = oidcUrl;
        if (clientId) options.clientId = clientId;
        await login(ctx, options);
        break;
      }
      case 'kinit': {
        const options: Parameters<typeof kinit>[1] = { pkinitCheck: !values['no-pkinit-check'] };
        const cache = s('cache');
        const path = s('kinit');
        if (cache) options.cache = cache;
        if (path) options.kinit = path;
        await kinit(ctx, options);
        break;
      }
      case 'kdestroy': {
        const options: Parameters<typeof kdestroy>[1] = {};
        const cache = s('cache');
        const path = s('kinit');
        if (cache) options.cache = cache;
        if (path) options.kinit = path;
        await kdestroy(ctx, options);
        break;
      }
      case 'whoami':
        await whoami(ctx, { json: Boolean(values['json']) });
        break;
      case 'logout':
        await logout(ctx, { revoke: !values['no-revoke'] });
        break;
    }
    return EXIT.ok;
  } catch (error) {
    if (error instanceof CliError) {
      ctx.err(`graal ${name}: ${error.message}\n${error.hint ? `${error.hint}\n` : ''}`);
      return error.exitCode;
    }
    ctx.err(`graal ${name}: unexpected error: ${error instanceof Error ? error.message : String(error)}\n`);
    return EXIT.error;
  }
}
