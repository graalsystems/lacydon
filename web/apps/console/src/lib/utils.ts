// SPDX-License-Identifier: Apache-2.0
// `cn` vit dans le design system : son tailwind-merge connaît les échelles graal (tailles `text-table`,
// `text-control`, rayons `rounded-card`/`rounded-pill`…), sans quoi `text-table` serait pris pour une
// couleur et supprimé par `text-muted-foreground`.
export { cn } from '@graalsystems/react/cn';
