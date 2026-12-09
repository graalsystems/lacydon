package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.iceberg.types.Type;
import org.apache.iceberg.types.Types;

import java.util.stream.Collectors;

/**
 * Les types Iceberg NORMALISÉS pour le catalogue (2026-10-19) : la forme canonique d'Iceberg en
 * minuscules, sans les identifiants de champs que {@code Type#toString} imprime pour les types imbriqués
 * ({@code struct<1: a: optional int>} devient {@code struct<a: int>}), et le type tel que Trino le lit
 * (connecteur {@code iceberg} de Trino 483, table de correspondance de sa documentation).
 */
public final class IcebergTypes {

    private IcebergTypes() {
    }

    /** {@code long}, {@code decimal(10,2)}, {@code timestamptz}, {@code list<string>}, {@code map<string, long>}… */
    public static String normalize(Type type) {
        if (type == null) {
            return null;
        }
        return switch (type.typeId()) {
            case BOOLEAN -> "boolean";
            case INTEGER -> "int";
            case LONG -> "long";
            case FLOAT -> "float";
            case DOUBLE -> "double";
            case DATE -> "date";
            case TIME -> "time";
            case TIMESTAMP -> ((Types.TimestampType) type).shouldAdjustToUTC() ? "timestamptz" : "timestamp";
            case TIMESTAMP_NANO -> ((Types.TimestampNanoType) type).shouldAdjustToUTC() ? "timestamptz_ns" : "timestamp_ns";
            case STRING -> "string";
            case UUID -> "uuid";
            case FIXED -> "fixed[" + ((Types.FixedType) type).length() + "]";
            case BINARY -> "binary";
            case DECIMAL -> "decimal(" + ((Types.DecimalType) type).precision() + "," + ((Types.DecimalType) type).scale() + ")";
            case STRUCT -> "struct<" + type.asStructType().fields().stream()
                    .map(f -> f.name() + ": " + normalize(f.type())).collect(Collectors.joining(", ")) + ">";
            case LIST -> "list<" + normalize(type.asListType().elementType()) + ">";
            case MAP -> "map<" + normalize(type.asMapType().keyType()) + ", " + normalize(type.asMapType().valueType()) + ">";
            default -> type.toString().toLowerCase(java.util.Locale.ROOT);
        };
    }

    /** Le type Trino ({@code bigint}, {@code varchar}, {@code timestamp(6) with time zone}, {@code row(a integer)}…) ; {@code null} s'il n'en a pas. */
    public static String trino(Type type) {
        if (type == null) {
            return null;
        }
        return switch (type.typeId()) {
            case BOOLEAN -> "boolean";
            case INTEGER -> "integer";
            case LONG -> "bigint";
            case FLOAT -> "real";
            case DOUBLE -> "double";
            case DATE -> "date";
            case TIME -> "time(6)";
            case TIMESTAMP -> ((Types.TimestampType) type).shouldAdjustToUTC() ? "timestamp(6) with time zone" : "timestamp(6)";
            case TIMESTAMP_NANO -> ((Types.TimestampNanoType) type).shouldAdjustToUTC() ? "timestamp(9) with time zone" : "timestamp(9)";
            case STRING -> "varchar";
            case UUID -> "uuid";
            case FIXED, BINARY -> "varbinary";
            case DECIMAL -> "decimal(" + ((Types.DecimalType) type).precision() + "," + ((Types.DecimalType) type).scale() + ")";
            case STRUCT -> {
                java.util.List<String> fields = new java.util.ArrayList<>();
                for (Types.NestedField f : type.asStructType().fields()) {
                    String t = trino(f.type());
                    if (t == null) {
                        yield null;
                    }
                    fields.add("\"" + f.name().replace("\"", "\"\"") + "\" " + t);
                }
                yield "row(" + String.join(", ", fields) + ")";
            }
            case LIST -> {
                String element = trino(type.asListType().elementType());
                yield element == null ? null : "array(" + element + ")";
            }
            case MAP -> {
                String key = trino(type.asMapType().keyType());
                String value = trino(type.asMapType().valueType());
                yield key == null || value == null ? null : "map(" + key + ", " + value + ")";
            }
            default -> null;
        };
    }
}
