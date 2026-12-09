package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Un client Thrift MINIMAL du métastore Hive (ADR 0106, lot H2a) : protocole binaire, transport non
 * tramé, SANS authentification. La négociation SASL GSSAPI d'un métastore kerbérisé est retirée au lot K4 de l'ADR
 * 0114 (2026-11-25) : graal-api ne parle plus Kerberos, le test d'un métastore kerbérisé passe par un run.
 * En lecture seulement : {@code get_all_databases}, {@code get_all_tables}, et la lecture d'une table par
 * {@code get_table_req} (Hive 3 et 4, qui ont retiré {@code get_table}), repliée sur {@code get_table} pour un
 * métastore qui ne la connaît pas (Hive 2.x). Rien d'autre du protocole n'est servi : le client ne sait pas écrire.
 *
 * <p>Le métastore n'est pas une source de confiance : chaque chaîne, chaque liste et chaque réponse sont bornées
 * ({@value #MAX_STRING} octets, {@value #MAX_ENTRIES} éléments, {@value #MAX_REPLY} octets), la profondeur d'une
 * structure inconnue aussi, et un délai de lecture borne chaque attente.</p>
 */
final class HiveMetastoreClient implements Closeable {

    static final int MAX_STRING = 1 << 20;
    static final int MAX_ENTRIES = 100_000;
    static final int MAX_REPLY = 64 << 20;
    private static final int MAX_DEPTH = 32;

    // Thrift binaire : version 1, types de message, types de champ.
    private static final int VERSION_1 = 0x80010000;
    private static final int VERSION_MASK = 0xffff0000;
    private static final byte CALL = 1;
    private static final byte REPLY = 2;
    private static final byte EXCEPTION = 3;
    private static final byte STOP = 0;
    private static final byte BOOL = 2;
    private static final byte BYTE = 3;
    private static final byte DOUBLE = 4;
    private static final byte I16 = 6;
    private static final byte I32 = 8;
    private static final byte I64 = 10;
    private static final byte STRING = 11;
    private static final byte STRUCT = 12;
    private static final byte MAP = 13;
    private static final byte SET = 14;
    private static final byte LIST = 15;

    /** Une colonne d'une table Hive. */
    record Column(String name, String type, String comment) {
    }

    /** Ce que la sonde et la récolte lisent d'une table. */
    record Table(String database, String name, String owner, String tableType, String location, String inputFormat,
                 List<Column> columns, List<Column> partitionKeys, Map<String, String> parameters) {
    }

    /** Le métastore a répondu, mais par une erreur (exception déclarée ou {@code TApplicationException}). */
    static class MetastoreException extends IOException {
        MetastoreException(String message) {
            super(message);
        }
    }

    /** {@code TApplicationException} de type {@code UNKNOWN_METHOD} : le métastore ne connaît pas cet appel. */
    static final class UnknownMethodException extends MetastoreException {
        UnknownMethodException(String message) {
            super(message);
        }
    }

    private static final int UNKNOWN_METHOD = 1;

    private final Socket socket;
    private final Bounded bounded;
    private final DataInputStream in;
    private final DataOutputStream out;
    private int sequence;

    private <I extends InputStream & Bounded> HiveMetastoreClient(Socket socket, I in, OutputStream out) {
        this.socket = socket;
        this.bounded = in;
        this.in = new DataInputStream(in);
        this.out = new DataOutputStream(out);
    }

    /** Ouvre la connexion, sans authentification (un métastore SASL refuse la première trame, nommé). */
    static HiveMetastoreClient open(String host, int port, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            socket.setSoTimeout(readTimeoutMs);
            return new HiveMetastoreClient(socket, new BoundedInput(socket.getInputStream()), socket.getOutputStream());
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    List<String> databases() throws IOException {
        call("get_all_databases", args -> {
        });
        return reply("get_all_databases", type -> readStringList(type));
    }

    List<String> tables(String database) throws IOException {
        call("get_all_tables", args -> writeStringField(args, (short) 1, database));
        return reply("get_all_tables", type -> readStringList(type));
    }

    Table table(String database, String name) throws IOException {
        try {
            // get_table_req(GetTableRequest{1: dbName, 2: tblName}) → GetTableResult{1: table}
            call("get_table_req", args -> {
                args.writeByte(STRUCT);
                args.writeShort(1);
                writeStringField(args, (short) 1, database);
                writeStringField(args, (short) 2, name);
                args.writeByte(STOP);
            });
            return reply("get_table_req", type -> {
                expect(type, STRUCT);
                Table table = null;
                while (true) {
                    byte field = this.in.readByte();
                    if (field == STOP) {
                        break;
                    }
                    short id = this.in.readShort();
                    if (id == 1 && field == STRUCT) {
                        table = readTable();
                    } else {
                        skip(field, 1);
                    }
                }
                if (table == null) {
                    throw new MetastoreException("get_table_req returned no table");
                }
                return table;
            });
        } catch (UnknownMethodException e) {
            call("get_table", args -> {
                writeStringField(args, (short) 1, database);
                writeStringField(args, (short) 2, name);
            });
            return reply("get_table", type -> {
                expect(type, STRUCT);
                return readTable();
            });
        }
    }

    /**
     * Vrai si le métastore sert encore {@code get_table}, l'appel du client Hive 2.3.9 que Spark 3.5 embarque (jobs
     * {@code iceberg-migration} et {@code compare}). Hive 4.0 l'a retiré (« Invalid method name: 'get_table' », mesuré le
     * 2026-11-05 sur 4.0.1) : sa sonde Thrift passe, puis le run échoue. Une table qui n'existe pas suffit : une
     * {@code NoSuchObjectException} prouve que l'appel existe. Seul un refus {@code UNKNOWN_METHOD} rend faux : une
     * coupure ou un délai ne prouvent rien, et ne valent pas un avertissement.
     */
    boolean servesGetTable() throws IOException {
        try {
            call("get_table", args -> {
                writeStringField(args, (short) 1, "graal_probe_absent");
                writeStringField(args, (short) 2, "graal_probe_absent");
            });
            reply("get_table", type -> {
                expect(type, STRUCT);
                return readTable();
            });
            return true;
        } catch (UnknownMethodException e) {
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    @Override
    public void close() throws IOException {
        this.socket.close();
    }

    // --- écriture d'un appel ---

    @FunctionalInterface
    private interface Args {
        void write(DataOutputStream args) throws IOException;
    }

    private void call(String method, Args args) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        DataOutputStream message = new DataOutputStream(buffer);
        message.writeInt(VERSION_1 | CALL);
        writeString(message, method);
        message.writeInt(++this.sequence);
        args.write(message);
        message.writeByte(STOP);
        byte[] bytes = buffer.toByteArray();
        this.bounded.newReply();
        this.out.write(bytes);
        this.out.flush();
    }

    private static void writeStringField(DataOutputStream out, short id, String value) throws IOException {
        out.writeByte(STRING);
        out.writeShort(id);
        writeString(out, value);
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    // --- lecture d'une réponse ---

    @FunctionalInterface
    private interface Success<T> {
        T read(byte type) throws IOException;
    }

    private <T> T reply(String method, Success<T> success) throws IOException {
        int version = this.in.readInt();
        if ((version & VERSION_MASK) != VERSION_1) {
            throw new MetastoreException("not a Thrift binary reply (is the metastore framed, TLS or SASL-only?)");
        }
        byte kind = (byte) (version & 0xff);
        String name = readString();
        int sequence = this.in.readInt();
        if (!method.equals(name) || sequence != this.sequence) {
            throw new MetastoreException("Thrift reply out of order");
        }
        if (kind == EXCEPTION) {
            // TApplicationException{1: message, 2: type}
            String message = null;
            int type = 0;
            while (true) {
                byte field = this.in.readByte();
                if (field == STOP) {
                    break;
                }
                short id = this.in.readShort();
                if (id == 1 && field == STRING) {
                    message = readString();
                } else if (id == 2 && field == I32) {
                    type = this.in.readInt();
                } else {
                    skip(field, 1);
                }
            }
            String text = message == null ? "metastore error" : message;
            throw type == UNKNOWN_METHOD ? new UnknownMethodException(text) : new MetastoreException(text);
        }
        if (kind != REPLY) {
            throw new MetastoreException("unexpected Thrift message type " + kind);
        }
        T result = null;
        String error = null;
        while (true) {
            byte type = this.in.readByte();
            if (type == STOP) {
                break;
            }
            short id = this.in.readShort();
            if (id == 0) {
                result = success.read(type);
            } else if (type == STRUCT) {
                // une exception déclarée (MetaException, NoSuchObjectException…) : son champ 1 est le message
                error = readExceptionMessage(0);
            } else {
                skip(type, 0);
            }
        }
        if (error != null) {
            throw new MetastoreException(error);
        }
        if (result == null) {
            throw new MetastoreException(method + " returned no result");
        }
        return result;
    }

    private String readExceptionMessage(int depth) throws IOException {
        String message = null;
        while (true) {
            byte type = this.in.readByte();
            if (type == STOP) {
                return message == null ? "metastore error" : message;
            }
            short id = this.in.readShort();
            if (id == 1 && type == STRING) {
                message = readString();
            } else {
                skip(type, depth + 1);
            }
        }
    }

    private List<String> readStringList(byte type) throws IOException {
        if (type != LIST && type != SET) {
            throw new MetastoreException("expected a list, got Thrift type " + type);
        }
        byte element = this.in.readByte();
        int size = size(this.in.readInt());
        List<String> values = new ArrayList<>(Math.min(size, 1024));
        for (int i = 0; i < size; i++) {
            if (element != STRING) {
                skip(element, 1);
            } else {
                values.add(readString());
            }
        }
        return values;
    }

    private Table readTable() throws IOException {
        String name = null;
        String database = null;
        String owner = null;
        String tableType = null;
        String location = null;
        String inputFormat = null;
        List<Column> columns = List.of();
        List<Column> partitionKeys = List.of();
        Map<String, String> parameters = Map.of();
        while (true) {
            byte type = this.in.readByte();
            if (type == STOP) {
                break;
            }
            short id = this.in.readShort();
            switch (id) {
                case 1 -> name = stringOrSkip(type);
                case 2 -> database = stringOrSkip(type);
                case 3 -> owner = stringOrSkip(type);
                case 7 -> {
                    expect(type, STRUCT);
                    StorageDescriptor sd = readStorageDescriptor();
                    columns = sd.columns();
                    location = sd.location();
                    inputFormat = sd.inputFormat();
                }
                case 8 -> partitionKeys = readColumns(type);
                case 9 -> parameters = readStringMap(type);
                case 12 -> tableType = stringOrSkip(type);
                default -> skip(type, 1);
            }
        }
        return new Table(database, name, owner, tableType, location, inputFormat, columns, partitionKeys, parameters);
    }

    private record StorageDescriptor(List<Column> columns, String location, String inputFormat) {
    }

    private StorageDescriptor readStorageDescriptor() throws IOException {
        List<Column> columns = List.of();
        String location = null;
        String inputFormat = null;
        while (true) {
            byte type = this.in.readByte();
            if (type == STOP) {
                return new StorageDescriptor(columns, location, inputFormat);
            }
            short id = this.in.readShort();
            switch (id) {
                case 1 -> columns = readColumns(type);
                case 2 -> location = stringOrSkip(type);
                case 3 -> inputFormat = stringOrSkip(type);
                default -> skip(type, 2);
            }
        }
    }

    private List<Column> readColumns(byte type) throws IOException {
        expect(type, LIST);
        byte element = this.in.readByte();
        int size = size(this.in.readInt());
        List<Column> columns = new ArrayList<>(Math.min(size, 1024));
        for (int i = 0; i < size; i++) {
            if (element != STRUCT) {
                skip(element, 2);
                continue;
            }
            String name = null;
            String columnType = null;
            String comment = null;
            while (true) {
                byte field = this.in.readByte();
                if (field == STOP) {
                    break;
                }
                short id = this.in.readShort();
                switch (id) {
                    case 1 -> name = stringOrSkip(field);
                    case 2 -> columnType = stringOrSkip(field);
                    case 3 -> comment = stringOrSkip(field);
                    default -> skip(field, 3);
                }
            }
            columns.add(new Column(name, columnType, comment));
        }
        return columns;
    }

    private Map<String, String> readStringMap(byte type) throws IOException {
        expect(type, MAP);
        byte key = this.in.readByte();
        byte value = this.in.readByte();
        int size = size(this.in.readInt());
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            if (key == STRING && value == STRING) {
                map.put(readString(), readString());
            } else {
                skip(key, 2);
                skip(value, 2);
            }
        }
        return map;
    }

    private String stringOrSkip(byte type) throws IOException {
        if (type == STRING) {
            return readString();
        }
        skip(type, 1);
        return null;
    }

    private String readString() throws IOException {
        return new String(readBounded(this.in, this.in.readInt(), MAX_STRING), StandardCharsets.UTF_8);
    }

    /** Saute une valeur d'un type quelconque, profondeur et tailles bornées. */
    private void skip(byte type, int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new MetastoreException("Thrift structure nested too deeply");
        }
        switch (type) {
            case BOOL, BYTE -> this.in.readByte();
            case I16 -> this.in.readShort();
            case I32 -> this.in.readInt();
            case I64, DOUBLE -> this.in.readLong();
            case STRING -> readBounded(this.in, this.in.readInt(), MAX_STRING);
            case STRUCT -> {
                while (true) {
                    byte field = this.in.readByte();
                    if (field == STOP) {
                        return;
                    }
                    this.in.readShort();
                    skip(field, depth + 1);
                }
            }
            case MAP -> {
                byte key = this.in.readByte();
                byte value = this.in.readByte();
                int size = size(this.in.readInt());
                for (int i = 0; i < size; i++) {
                    skip(key, depth + 1);
                    skip(value, depth + 1);
                }
            }
            case SET, LIST -> {
                byte element = this.in.readByte();
                int size = size(this.in.readInt());
                for (int i = 0; i < size; i++) {
                    skip(element, depth + 1);
                }
            }
            default -> throw new MetastoreException("unknown Thrift type " + type);
        }
    }

    private static void expect(byte type, byte expected) throws MetastoreException {
        if (type != expected) {
            throw new MetastoreException("expected Thrift type " + expected + ", got " + type);
        }
    }

    private static int size(int size) throws MetastoreException {
        if (size < 0 || size > MAX_ENTRIES) {
            throw new MetastoreException("Thrift collection of " + size + " elements refused (" + MAX_ENTRIES + " at most)");
        }
        return size;
    }

    private static byte[] readBounded(DataInputStream in, int length, int max) throws IOException {
        if (length < 0 || length > max) {
            throw new MetastoreException("Thrift value of " + length + " bytes refused (" + max + " at most)");
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }

    /** Le flux d'une connexion non tramée, borné à {@value #MAX_REPLY} octets par réponse. */
    private static final class BoundedInput extends InputStream implements Bounded {
        private final InputStream in;
        private long read;

        BoundedInput(InputStream in) {
            this.in = in;
        }

        @Override
        public void newReply() {
            this.read = 0;
        }

        private void count(long n) throws MetastoreException {
            this.read += n;
            if (this.read > MAX_REPLY) {
                throw new MetastoreException("Thrift reply refused (" + MAX_REPLY + " bytes at most)");
            }
        }

        @Override
        public int read() throws IOException {
            int b = this.in.read();
            if (b < 0) {
                throw new EOFException("connection closed by the metastore");
            }
            count(1);
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = this.in.read(b, off, len);
            if (n < 0) {
                throw new EOFException("connection closed by the metastore");
            }
            count(n);
            return n;
        }
    }

    /** Une entrée dont la borne repart à zéro à chaque appel. */
    private interface Bounded {
        void newReply();
    }
}
