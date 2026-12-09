// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { en } from '@/i18n/locales/en';
import { fr } from '@/i18n/locales/fr';
import { IDENTITY_REFUSALS, identityRefusal, identityServerError } from './identity-refusals';

const t = ((key: string) => key) as unknown as TFunction;
const invalid = (message: string) =>
  new ApiError(400, { code: 'KERBEROS_IDENTITY_INVALID', message: `Kerberos identity invalid: ${message}` });

describe('identités Kerberos — refus nommés du serveur (lot K3)', () => {
  it('chaque refus nommé du serveur va sous SON champ, traduit (textes fixes de KerberosClusterSecrets)', () => {
    const cases: [string, string, string][] = [
      [
        'namespace graal-run of infrastructure i is the run namespace of the platform',
        'infrastructure',
        'runNamespace',
      ],
      [
        'namespace equipe of infrastructure i is not exclusive to it on its cluster: its Secrets would be mounted by other runs too',
        'infrastructure',
        'sharedNamespace',
      ],
      [
        'namespace equipe of infrastructure i is also the namespace of 1 other infrastructure(s) of the tenant on the same cluster',
        'infrastructure',
        'sharedNamespace',
      ],
      [
        'secret_name names a Secret that graal creates (run, pull, managed warehouse, KDC or store): a Kerberos identity designates a Secret of the client only',
        'secretName',
        'secretNameReserved',
      ],
      ['principal must be in the realm of realm_id (@AD.ENERGIE.FR)', 'principal', 'principalRealm'],
      ['realm_id designates the realm of the managed KDC: use the source managed', 'realm', 'realmManaged'],
    ];
    for (const [message, field, key] of cases) {
      const mapped = identityServerError(t)(invalid(message));
      expect(mapped.fields, message).toEqual({ [field]: `kerberosK2.identities.form.refusals.${key}` });
      expect(mapped.message).toBe(`kerberosK2.identities.form.refusals.${key}`);
    }
  });

  it('403 de /infrastructure/edit : sous l’infrastructure ; un autre 403 garde le texte générique', () => {
    const forbidden = new ApiError(403, {
      code: 'UNAUTHORIZED',
      message: 'You need at one of the following action: /infrastructure/edit on infrastructure i',
    });
    expect(identityRefusal(forbidden)?.key).toBe('infrastructureForbidden');
    const project = new ApiError(403, { code: 'UNAUTHORIZED', message: 'You need: /project/edit' });
    expect(identityServerError(t)(project)).toEqual({ message: 'kerberosK2.forbidden' });
  });

  it('un refus inconnu garde le texte de k2Failure ; un 400 au même texte mais d’un autre statut ne se lit pas', () => {
    expect(identityServerError(t)(invalid('quelque chose de neuf')).fields).toBeUndefined();
    expect(
      identityRefusal(new ApiError(409, { message: 'is the run namespace of the platform' })),
    ).toBeUndefined();
  });

  it('chaque clé de refus est traduite en fr et en en', () => {
    for (const refusal of IDENTITY_REFUSALS) {
      expect(fr.kerberosK2.identities.form.refusals[refusal.key], refusal.key).toBeTruthy();
      expect(en.kerberosK2.identities.form.refusals[refusal.key], refusal.key).toBeTruthy();
    }
  });
});
