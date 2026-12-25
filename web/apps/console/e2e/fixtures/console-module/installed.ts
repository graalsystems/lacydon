// SPDX-License-Identifier: Apache-2.0
// A sample add-on module, for the tests of the console: never part of an ordinary build.
import { FlaskRoundIcon, StampIcon } from 'lucide-react';
import type { ConsoleModule } from '@/modules/types';

export const installedModules: readonly ConsoleModule[] = [
  {
    id: 'sample',
    locales: {
      fr: {
        reports: 'Rapports témoins',
        stamps: 'Tampons',
        tab: 'Témoin',
        reserved: 'Réservé',
        page: 'Page témoin',
      },
      en: {
        reports: 'Sample reports',
        stamps: 'Stamps',
        tab: 'Sample',
        reserved: 'Reserved',
        page: 'Sample page',
      },
    },
    pages: [
      {
        path: 'reports',
        feature: 'reports',
        group: 'data',
        icon: FlaskRoundIcon,
        labelKey: 'reports',
        component: () => import('./page'),
      },
      {
        path: 'stamps',
        feature: 'reports',
        group: 'settings',
        icon: StampIcon,
        labelKey: 'stamps',
        permission: '/tenant/admin',
        component: () => import('./page'),
      },
    ],
    tableTabs: [
      { id: 'facts', feature: 'table-facts', labelKey: 'tab', component: () => import('./tab') },
      {
        id: 'reserved',
        feature: 'table-facts',
        labelKey: 'reserved',
        permission: '/tenant/admin',
        component: () => import('./tab'),
      },
    ],
  },
];
