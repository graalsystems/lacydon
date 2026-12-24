// SPDX-License-Identifier: Apache-2.0
import { PARQUET_SNAPPY_BASE64, PARQUET_ZSTD_BASE64, PNG_BASE64 } from './file-preview-binaries';
import { fromBytes, type VirtualFile } from './ranged-response';

/**
 * Content of the files served by the mocks on download (bucket objects, libraries), so that
 * the preview shows a real rendering of each format. Chosen by NAME, as a real storage returning
 * the object would: deterministic, replayable, without a clock.
 *
 * Two contents are there to exercise the preview guardrails:
 * - `report.html` carries a `<script>` and an `onerror`: the preview must show them as SOURCE;
 * - the raw eco2mix export is ~0.9 MiB: the preview reads only the first 512 KiB and says so.
 */

const encode = (text: string) => new TextEncoder().encode(text);

function fromBase64(base64: string): Uint8Array {
  const binary = atob(base64);
  const bytes = new Uint8Array(binary.length);
  for (let index = 0; index < binary.length; index += 1) bytes[index] = binary.charCodeAt(index);
  return bytes;
}

/** A one-page PDF, written by hand (standard Helvetica font, exact `xref` table). */
export function makePdf(lines: readonly string[]): Uint8Array {
  const text = lines
    .map((line, index) => `BT /F1 ${index === 0 ? 20 : 12} Tf 72 ${770 - index * 26} Td (${line}) Tj ET`)
    .join('\n');
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>',
    `<< /Length ${text.length} >>\nstream\n${text}\nendstream`,
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
  ];
  let out = '%PDF-1.4\n';
  const offsets: number[] = [];
  objects.forEach((object, index) => {
    offsets.push(out.length);
    out += `${index + 1} 0 obj\n${object}\nendobj\n`;
  });
  const xref = out.length;
  out += `xref\n0 ${objects.length + 1}\n0000000000 65535 f \n`;
  out += offsets.map((offset) => `${String(offset).padStart(10, '0')} 00000 n \n`).join('');
  out += `trailer\n<< /Size ${objects.length + 1} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF\n`;
  return encode(out);
}

const REGIONS = [
  'Auvergne-Rhone-Alpes',
  'Bretagne',
  'Grand Est',
  'Hauts-de-France',
  'Ile-de-France',
  'Occitanie',
];

/** Semicolon-separated eco2mix export, like RTE's: `rows` hourly rows. */
function eco2mixCsv(rows: number): string {
  const lines = [
    'Code INSEE région;Région;Date - Heure;Consommation (MW);Thermique (MW);Nucléaire (MW);Éolien (MW)',
  ];
  for (let index = 0; index < rows; index += 1) {
    const region = REGIONS[index % REGIONS.length] as string;
    const hour = String(Math.floor(index / REGIONS.length) % 24).padStart(2, '0');
    const day = String(1 + (Math.floor(index / (REGIONS.length * 24)) % 28)).padStart(2, '0');
    const consumption = 3800 + ((index * 37) % 2900);
    lines.push(
      `${84 + (index % REGIONS.length)};${region};2025-01-${day}T${hour}:00:00+01:00;${consumption};${(index * 13) % 900};${(index * 29) % 6100};${(index * 7) % 1400}`,
    );
  }
  return `${lines.join('\n')}\n`;
}

const TEXT: Record<string, string> = {
  py: `"""Preparation of regional consumption: join with temperatures (act 3)."""
from pyspark.sql import SparkSession, functions as F

spark = SparkSession.builder.appName("prepare_conso").getOrCreate()

conso = spark.read.parquet("s3a://energie-demo/raw/eco2mix/")
temperature = spark.read.parquet("s3a://energie-demo/raw/temperature/")

joined = (
    conso.join(temperature, on=["region", "date_heure"], how="left")
    .withColumn("annee", F.year("date_heure"))
    .filter(F.col("consommation_mw").isNotNull())
)

joined.write.mode("overwrite").partitionBy("annee").parquet(
    "s3a://energie-demo/curated/conso_temperature/"
)
print(f"{joined.count()} rows written")
`,
  sql: `-- Average consumption per region and per month (demo warehouse)
SELECT region,
       date_trunc('month', date_heure) AS mois,
       round(avg(consommation_mw))     AS conso_average_mw,
       round(avg(temperature_c), 1)    AS temperature_moyenne_c
FROM curated.conso_temperature
WHERE date_heure >= DATE '2025-01-01'
GROUP BY 1, 2
ORDER BY 1, 2;
`,
  yaml: `# Schedule of the energy demo pipeline
name: conso-temperature
schedule: "0 6 * * *"
steps:
  - id: ingestion
    job: ingestion-eco2mix
  - id: preparation
    job: prepare-conso
    depends_on: [ingestion]
  - id: report
    job: energy-report-sas
    depends_on: [preparation]
notifications:
  on_failure: [team-data@energie-demo.example]
`,
  xml: `<?xml version="1.0" encoding="UTF-8"?>
<!-- Extract of an RTE export: the <script> tag below must be displayed as text. -->
<export source="rte-eco2mix" genere="2025-02-01T06:00:00+01:00">
  <region code="84" nom="Auvergne-Rhône-Alpes">
    <mesure heure="2025-01-06T08:00:00+01:00" consommation_mw="7412" />
    <mesure heure="2025-01-06T09:00:00+01:00" consommation_mw="7655" />
  </region>
  <script>window.__graalPreviewXss = 'xml'</script>
</export>
`,
  md: `# energie-demo

Bucket of the "energy" demo: raw eco2mix exports (\`raw/\`), prepared data
(\`curated/\`) and reports published by the jobs (\`reports/\`).

- **raw/eco2mix/**: hourly regional consumption, Parquet zstd
- **raw/temperature/**: daily temperatures, Parquet zstd
- **curated/conso_temperature/**: the join, written by \`prepare_conso.py\`
`,
  txt: `pyspark==3.5.3
pandas==2.2.3
pyarrow==18.1.0
scikit-learn==1.5.2
`,
  html: `<!doctype html>
<html lang="en">
<head><title>Energy report</title></head>
<body>
  <h1>Energy report — January 2025</h1>
  <script>window.__graalPreviewXss = 'html'</script>
  <img src="x" onerror="window.__graalPreviewXss = 'img'">
</body>
</html>
`,
};

const JSON_DOCUMENT = JSON.stringify({
  genere: '2025-02-01T06:00:00+01:00',
  source: 'rte-eco2mix',
  regions: REGIONS.slice(0, 3).map((deviceName, index) => ({
    deviceName,
    consommation_moyenne_mw: 4200 + index * 900,
    pic: { heure: '2025-01-08T19:00:00+01:00', consommation_mw: 6100 + index * 950 },
  })),
  warnings: [],
});

/** The content served for `name` (last segment or full path). */
export function previewContent(name: string): Uint8Array {
  const lower = name.toLowerCase();
  const extension = lower.includes('.') ? lower.slice(lower.lastIndexOf('.') + 1) : '';
  if (lower.includes('eco2mix-brut') && extension === 'csv') return encode(eco2mixCsv(14_000));
  if (lower.endsWith('requirements.txt')) return encode(TEXT['txt'] as string);
  if (lower.endsWith('mlmodel'))
    return encode(
      'artifact_path: model\nflavors:\n  sklearn:\n    sklearn_version: 1.5.2\n    pickled_model: model.pkl\n',
    );
  switch (extension) {
    case 'parquet':
      return fromBase64(lower.includes('zstd') ? PARQUET_ZSTD_BASE64 : PARQUET_SNAPPY_BASE64);
    case 'png':
      return fromBase64(PNG_BASE64);
    case 'pdf':
      return makePdf([
        'Consumption report - January 2025',
        'Average national consumption: 61,240 MW',
        'Peak of the month: January 8, 19:00 (83,100 MW)',
        'Source : RTE eco2mix, data consolidees',
      ]);
    case 'csv':
      return encode(eco2mixCsv(24));
    case 'json':
      return encode(JSON_DOCUMENT);
    case 'yml':
      return encode(TEXT['yaml'] as string);
    case 'py':
    case 'sql':
    case 'yaml':
    case 'xml':
    case 'md':
    case 'txt':
    case 'html':
      return encode(TEXT[extension] as string);
    default:
      // Binary: a zip header (`.whl`, `.jar`, `.xlsx`) then null bytes.
      return new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00]);
  }
}

/**
 * Size of the "big" Parquet of the preview (`measurements-2019-2025.zstd.parquet`): beyond the 32 MiB that a
 * backend without `Range` let read — only the preview BY RANGES opens it (2026-10-30).
 */
export const BIG_PARQUET_PADDING = 40 * 1024 * 1024;

/**
 * A VALID Parquet of `base.length + padding` bytes, never materialized: the data pages of `base`,
 * then `padding` null bytes, then its footer. The footer offsets are absolute and point to
 * bytes placed BEFORE the padding: they stay correct, and a reader never reads the zeros.
 */
export function paddedParquet(base: Uint8Array, padding: number): VirtualFile {
  const view = new DataView(base.buffer, base.byteOffset, base.byteLength);
  const footerStart = base.length - 8 - view.getUint32(base.length - 8, true);
  const head = base.subarray(0, footerStart);
  const tail = base.subarray(footerStart);
  const size = head.length + padding + tail.length;
  return {
    size,
    slice: (start, end) => {
      const from = Math.max(0, start);
      const to = Math.min(size, end);
      const out = new Uint8Array(Math.max(0, to - from));
      const copy = (segment: Uint8Array, at: number) => {
        const a = Math.max(from, at);
        const b = Math.min(to, at + segment.length);
        if (b > a) out.set(segment.subarray(a - at, b - at), a - from);
      };
      copy(head, 0);
      copy(tail, head.length + padding);
      return out;
    },
  };
}

/** The file served for `name`: the content of {@link previewContent}, except the big Parquet (virtual). */
export function previewFile(name: string): VirtualFile {
  const lower = name.toLowerCase();
  if (lower.endsWith('measurements-2019-2025.zstd.parquet'))
    return paddedParquet(fromBase64(PARQUET_ZSTD_BASE64), BIG_PARQUET_PADDING);
  return fromBytes(previewContent(name));
}
