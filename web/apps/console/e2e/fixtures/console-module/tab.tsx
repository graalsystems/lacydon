// SPDX-License-Identifier: Apache-2.0
import type { ModuleTableTabProps } from '@/modules/types';

export default function SampleTab({ path, table }: ModuleTableTabProps) {
  return (
    <p className="font-mono text-xs" data-testid="sample-tab">
      {`${path.layer}.${path.database}.${path.table} ${table.id ?? ''}`}
    </p>
  );
}
