// SPDX-License-Identifier: Apache-2.0
import { lazy, type ComponentType } from 'react';

type Loader = () => Promise<{ default: ComponentType<object> }>;

const loaded = new WeakMap<object, ComponentType<object>>();

/** One lazy component per loader: `lazy()` called during a render would remount the screen each time. */
export function lazyComponent<Props extends object>(
  load: () => Promise<{ default: ComponentType<Props> }>,
): ComponentType<Props> {
  let component = loaded.get(load);
  if (!component) {
    component = lazy(load as unknown as Loader);
    loaded.set(load, component);
  }
  return component as unknown as ComponentType<Props>;
}
