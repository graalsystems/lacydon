// SPDX-License-Identifier: Apache-2.0
import { createRootRoute, Outlet } from '@tanstack/react-router';

/** Root route: the providers (theme, Query, Tooltip, Motion) live in main.tsx. */
export const Route = createRootRoute({
  component: () => <Outlet />,
});
