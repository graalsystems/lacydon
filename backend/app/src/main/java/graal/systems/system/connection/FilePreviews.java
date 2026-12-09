package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.epam.parso.Column;
import com.epam.parso.SasFileReader;
import com.epam.parso.impl.SasFileReaderImpl;
import com.opencsv.CSVParser;
import com.opencsv.CSVParserBuilder;
import com.opencsv.CSVReader;
import com.opencsv.CSVReaderBuilder;
import graal.systems.system.ConnectionInspection;
import graal.systems.system.StandardErrorCodes;
import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.column.page.PageReadStore;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.convert.GroupRecordConverter;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.io.ColumnIOFactory;
import org.apache.parquet.io.DelegatingSeekableInputStream;
import org.apache.parquet.io.InputFile;
import org.apache.parquet.io.MessageColumnIO;
import org.apache.parquet.io.RecordReader;
import org.apache.parquet.io.SeekableInputStream;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.Type;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Schéma inféré et premières lignes d'un fichier (F1.8, lot L07) : CSV/TSV, JSON (tableau ou une
 * ligne par objet), Parquet (pied de fichier, lu en mémoire sans système de fichiers Hadoop) et SAS
 * {@code .sas7bdat} (parso). Le format vient de l'extension ; tout le reste est refusé en
 * {@code CONNECTION_INVALID} nommé.
 *
 * <p>Bornes : 100 lignes, 64 Kio par cellule (coupée et suivie de « … », {@code truncated}), 200
 * colonnes. Le fichier entier est en mémoire : l'appelant borne sa taille avant de le lire.</p>
 */
public final class FilePreviews {

    static final int MAX_CELL_CHARS = 64 * 1024;
    static final int MAX_COLUMNS = 200;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern INTEGER = Pattern.compile("^-?[0-9]{1,18}$");
    private static final Pattern DECIMAL = Pattern.compile("^-?[0-9]*[.,][0-9]+(?:[eE][-+]?[0-9]+)?$");
    private static final Pattern DATE = Pattern.compile("^[0-9]{4}-[0-9]{2}-[0-9]{2}(?:[T ][0-9:.]+(?:Z|[+-][0-9:]+)?)?$");

    private FilePreviews() {
    }

    /** Le format d'un fichier par son extension, ou {@code null} s'il n'est pas lisible. */
    public static String format(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".csv")) {
            return "csv";
        } else if (lower.endsWith(".tsv")) {
            return "tsv";
        } else if (lower.endsWith(".jsonl") || lower.endsWith(".ndjson")) {
            return "jsonl";
        } else if (lower.endsWith(".json")) {
            return "json";
        } else if (lower.endsWith(".parquet")) {
            return "parquet";
        } else if (lower.endsWith(".sas7bdat")) {
            return "sas7bdat";
        }
        return null;
    }

    public static ConnectionInspection preview(String name, byte[] content, int limit) {
        String format = format(name);
        if (format == null) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException(
                    "no preview for this file type (csv, tsv, json, jsonl, parquet, sas7bdat)");
        }
        try {
            ConnectionInspection inspection = switch (format) {
                case "csv", "tsv" -> csv(content, limit, "tsv".equals(format) ? '\t' : 0);
                case "json", "jsonl" -> json(content, limit);
                case "parquet" -> parquet(content, limit);
                default -> sas(content, limit);
            };
            inspection.setFormat(format);
            return inspection;
        } catch (IOException | RuntimeException e) {
            if (e instanceof graal.systems.core.InternalException ie) {
                throw ie;
            }
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("the " + format + " file cannot be read");
        }
    }

    // ── CSV ────────────────────────────────────────────────────────────────────────────────────

    static ConnectionInspection csv(byte[] content, int limit, char forced) throws IOException {
        String text = new String(content, StandardCharsets.UTF_8);
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        char separator = forced != 0 ? forced : guessSeparator(text);
        CSVParser parser = new CSVParserBuilder().withSeparator(separator).build();
        ConnectionInspection inspection = new ConnectionInspection();
        try (CSVReader reader = new CSVReaderBuilder(new java.io.StringReader(text)).withCSVParser(parser).build()) {
            String[] header;
            try {
                header = reader.readNext();
            } catch (com.opencsv.exceptions.CsvValidationException e) {
                throw new IOException(e);
            }
            if (header == null) {
                return inspection;
            }
            int width = Math.min(header.length, MAX_COLUMNS);
            List<List<String>> raw = new ArrayList<>();
            String[] line;
            try {
                while (raw.size() <= limit && (line = reader.readNext()) != null) {
                    raw.add(Arrays.asList(line));
                }
            } catch (com.opencsv.exceptions.CsvValidationException e) {
                throw new IOException(e);
            }
            inspection.setTruncated(raw.size() > limit || header.length > MAX_COLUMNS);
            List<List<String>> rows = raw.subList(0, Math.min(limit, raw.size()));
            for (int i = 0; i < width; i++) {
                final int col = i;
                String type = inferType(rows.stream().map(r -> col < r.size() ? r.get(col) : null).toList());
                inspection.getColumns().add(new ConnectionInspection.Column(header[i].strip(), type, null));
            }
            for (List<String> r : rows) {
                List<Object> out = new ArrayList<>(width);
                for (int i = 0; i < width; i++) {
                    out.add(cell(i < r.size() ? r.get(i) : null, inspection));
                }
                inspection.getRows().add(out);
            }
        }
        return inspection;
    }

    private static char guessSeparator(String text) {
        int eol = text.indexOf('\n');
        String first = eol < 0 ? text : text.substring(0, eol);
        char best = ',';
        long count = first.chars().filter(c -> c == ',').count();
        for (char c : new char[]{';', '\t', '|'}) {
            long n = first.chars().filter(x -> x == c).count();
            if (n > count) {
                best = c;
                count = n;
            }
        }
        return best;
    }

    /** {@code integer}, {@code double}, {@code boolean}, {@code date}, {@code string} : la famille commune des valeurs non vides. */
    static String inferType(List<String> values) {
        boolean any = false;
        boolean integer = true;
        boolean decimal = true;
        boolean bool = true;
        boolean date = true;
        for (String v : values) {
            if (v == null || v.isBlank()) {
                continue;
            }
            any = true;
            String s = v.strip();
            integer &= INTEGER.matcher(s).matches();
            decimal &= INTEGER.matcher(s).matches() || DECIMAL.matcher(s).matches();
            bool &= s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false");
            date &= DATE.matcher(s).matches();
        }
        if (!any) {
            return "string";
        }
        return integer ? "integer" : decimal ? "double" : bool ? "boolean" : date ? "date" : "string";
    }

    // ── JSON ───────────────────────────────────────────────────────────────────────────────────

    static ConnectionInspection json(byte[] content, int limit) {
        String text = new String(content, StandardCharsets.UTF_8).strip();
        List<JsonNode> records = new ArrayList<>();
        boolean more = false;
        if (text.startsWith("[")) {
            JsonNode array = JSON.readTree(text);
            for (JsonNode n : array) {
                if (records.size() == limit) {
                    more = true;
                    break;
                }
                records.add(n);
            }
        } else {
            for (String line : text.split("\\R")) {
                if (line.isBlank()) {
                    continue;
                }
                if (records.size() == limit) {
                    more = true;
                    break;
                }
                records.add(JSON.readTree(line));
            }
        }
        Map<String, String> types = new LinkedHashMap<>();
        for (JsonNode r : records) {
            if (!r.isObject()) {
                throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("JSON records must be objects");
            }
            for (Map.Entry<String, JsonNode> e : r.properties()) {
                if (types.size() >= MAX_COLUMNS && !types.containsKey(e.getKey())) {
                    more = true;
                    continue;
                }
                String t = jsonType(e.getValue());
                types.merge(e.getKey(), t, (a, b) -> a.equals(b) || "null".equals(b) ? a : "null".equals(a) ? b
                        : (a.equals("integer") && b.equals("double")) || (a.equals("double") && b.equals("integer")) ? "double" : "string");
            }
        }
        ConnectionInspection inspection = new ConnectionInspection();
        types.forEach((k, t) -> inspection.getColumns().add(new ConnectionInspection.Column(k, "null".equals(t) ? "string" : t, null)));
        for (JsonNode r : records) {
            List<Object> row = new ArrayList<>();
            for (String k : types.keySet()) {
                JsonNode v = r.get(k);
                row.add(v == null || v.isNull() ? null : v.isValueNode() ? cell(v.asString(), inspection) : cell(v.toString(), inspection));
            }
            inspection.getRows().add(row);
        }
        inspection.setTruncated(inspection.isTruncated() || more);
        return inspection;
    }

    private static String jsonType(JsonNode v) {
        if (v == null || v.isNull()) {
            return "null";
        } else if (v.isIntegralNumber()) {
            return "integer";
        } else if (v.isNumber()) {
            return "double";
        } else if (v.isBoolean()) {
            return "boolean";
        } else if (v.isString()) {
            return DATE.matcher(v.asString()).matches() ? "date" : "string";
        }
        return v.isArray() ? "array" : "object";
    }

    // ── Parquet ────────────────────────────────────────────────────────────────────────────────

    static ConnectionInspection parquet(byte[] content, int limit) throws IOException {
        ConnectionInspection inspection = new ConnectionInspection();
        ParquetReadOptions options = ParquetReadOptions.builder(new PlainParquetConfiguration()).build();
        try (ParquetFileReader reader = ParquetFileReader.open(new BytesInputFile(content), options)) {
            MessageType schema = reader.getFooter().getFileMetaData().getSchema();
            List<Type> fields = schema.getFields();
            int width = Math.min(fields.size(), MAX_COLUMNS);
            inspection.setTruncated(fields.size() > MAX_COLUMNS);
            for (int i = 0; i < width; i++) {
                Type f = fields.get(i);
                inspection.getColumns().add(new ConnectionInspection.Column(f.getName(), parquetType(f),
                        f.getRepetition() != Type.Repetition.REQUIRED));
            }
            MessageColumnIO io = new ColumnIOFactory().getColumnIO(schema);
            PageReadStore pages;
            outer:
            while ((pages = reader.readNextRowGroup()) != null) {
                RecordReader<Group> records = io.getRecordReader(pages, new GroupRecordConverter(schema));
                for (long r = 0; r < pages.getRowCount(); r++) {
                    if (inspection.getRows().size() == limit) {
                        inspection.setTruncated(true);
                        break outer;
                    }
                    Group g = records.read();
                    List<Object> row = new ArrayList<>(width);
                    for (int i = 0; i < width; i++) {
                        row.add(g.getFieldRepetitionCount(i) == 0 ? null : cell(g.getValueToString(i, 0), inspection));
                    }
                    inspection.getRows().add(row);
                }
            }
        }
        return inspection;
    }

    private static String parquetType(Type f) {
        if (!f.isPrimitive()) {
            return "struct";
        }
        org.apache.parquet.schema.LogicalTypeAnnotation logical = f.getLogicalTypeAnnotation();
        if (logical instanceof org.apache.parquet.schema.LogicalTypeAnnotation.StringLogicalTypeAnnotation) {
            return "string";
        }
        if (logical instanceof org.apache.parquet.schema.LogicalTypeAnnotation.DateLogicalTypeAnnotation) {
            return "date";
        }
        if (logical instanceof org.apache.parquet.schema.LogicalTypeAnnotation.TimestampLogicalTypeAnnotation) {
            return "timestamp";
        }
        if (logical instanceof org.apache.parquet.schema.LogicalTypeAnnotation.DecimalLogicalTypeAnnotation) {
            return "decimal";
        }
        return switch (f.asPrimitiveType().getPrimitiveTypeName()) {
            case INT32, INT64 -> "integer";
            case FLOAT, DOUBLE -> "double";
            case BOOLEAN -> "boolean";
            default -> "binary";
        };
    }

    /** Un fichier Parquet tenu en mémoire. */
    static final class BytesInputFile implements InputFile {
        private final byte[] data;

        BytesInputFile(byte[] data) {
            this.data = data;
        }

        @Override
        public long getLength() {
            return this.data.length;
        }

        @Override
        public SeekableInputStream newStream() {
            SeekableBytes in = new SeekableBytes(this.data);
            return new DelegatingSeekableInputStream(in) {
                @Override
                public long getPos() {
                    return in.position();
                }

                @Override
                public void seek(long newPos) {
                    in.seek(newPos);
                }
            };
        }
    }

    private static final class SeekableBytes extends ByteArrayInputStream {
        SeekableBytes(byte[] data) {
            super(data);
        }

        long position() {
            return this.pos;
        }

        void seek(long position) {
            this.pos = (int) Math.min(Math.max(0, position), this.count);
        }
    }

    // ── SAS ────────────────────────────────────────────────────────────────────────────────────

    static ConnectionInspection sas(byte[] content, int limit) throws IOException {
        ConnectionInspection inspection = new ConnectionInspection();
        SasFileReader reader = new SasFileReaderImpl(new ByteArrayInputStream(content));
        List<Column> columns = reader.getColumns();
        if (columns == null || columns.isEmpty()) {
            // parso ne lève pas sur un fichier qui n'est pas du SAS : il rend zéro colonne.
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("not a sas7bdat file, or no column");
        }
        int width = Math.min(columns.size(), MAX_COLUMNS);
        inspection.setTruncated(columns.size() > MAX_COLUMNS);
        for (int i = 0; i < width; i++) {
            Column c = columns.get(i);
            String format = c.getFormat() == null ? "" : c.getFormat().getName();
            String type = Number.class.isAssignableFrom(c.getType())
                    ? (format.toUpperCase(Locale.ROOT).contains("DATE") ? "date" : "double") : "string";
            inspection.getColumns().add(new ConnectionInspection.Column(c.getName(), type, true));
        }
        long total = reader.getSasFileProperties().getRowCount();
        for (int r = 0; r < Math.min(limit, total); r++) {
            Object[] values = reader.readNext();
            if (values == null) {
                break;
            }
            List<Object> row = new ArrayList<>(width);
            for (int i = 0; i < width; i++) {
                Object v = i < values.length ? values[i] : null;
                row.add(v == null ? null : v instanceof Number n ? (Double.isNaN(n.doubleValue()) ? null : n)
                        : v instanceof java.util.Date d ? d.toInstant().toString() : cell(String.valueOf(v), inspection));
            }
            inspection.getRows().add(row);
        }
        inspection.setTruncated(inspection.isTruncated() || total > limit);
        return inspection;
    }

    private static Object cell(String value, ConnectionInspection inspection) {
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_CELL_CHARS) {
            inspection.setTruncated(true);
            return value.substring(0, MAX_CELL_CHARS) + "…";
        }
        return value;
    }

    /** Un lecteur utilisable en flux (SFTP, WebHDFS) : on lit au plus {@code max} octets, sinon refus. */
    static byte[] readAtMost(java.io.InputStream in, long max) throws IOException {
        byte[] data = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, max + 1));
        if (data.length > max) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("file too large to preview (more than " + max + " bytes)");
        }
        return data;
    }

}
