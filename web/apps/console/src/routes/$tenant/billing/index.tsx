// SPDX-License-Identifier: Apache-2.0
import { createFileRoute, redirect } from '@tanstack/react-router';

/** `/$tenant/billing` has no screen of its own: it opens the invoices (lot L01). */
export const Route = createFileRoute('/$tenant/billing/')({
  beforeLoad: ({ params }) => {
    throw redirect({ to: '/$tenant/billing/invoices', params: { tenant: params.tenant } });
  },
});
