// SPDX-License-Identifier: Apache-2.0
// `cn` lives in the design system: its tailwind-merge knows the graal scales (`text-table`,
// `text-control` sizes, `rounded-card`/`rounded-pill` radii…), without which `text-table` would be taken for a
// color and removed by `text-muted-foreground`.
export { cn } from '@graalsystems/react/cn';
