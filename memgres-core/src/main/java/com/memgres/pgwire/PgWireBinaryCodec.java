package com.memgres.pgwire;

import com.memgres.engine.Column;
import com.memgres.engine.DataType;
import com.memgres.engine.MemgresException;
import com.memgres.engine.PgInterval;
import com.memgres.engine.TypeCoercion;
import com.memgres.engine.util.Strs;
import io.netty.buffer.ByteBuf;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Binary encoding/decoding for PostgreSQL wire protocol values.
 * Handles parameter decoding, DataRow encoding, and COPY binary format.
 */
class PgWireBinaryCodec {

    // ---- Decoding: binary parameters from Bind ----

    /**
     * Decode a binary parameter from Bind into a Java object (usually String).
     * Uses the parameter OID from Parse to determine the type.
     */
    /** The types PostgreSQL carries as a four-byte unsigned oid. */
    private static boolean isOidLike(int oid) {
        switch (oid) {
            case 26:   // oid
            case 24:   // regproc
            case 28:   // xid
            case 29:   // cid
            case 2202: // regprocedure
            case 2203: // regoper
            case 2204: // regoperator
            case 2205: // regclass
            case 2206: // regtype
            case 3734: // regconfig
            case 3769: // regdictionary
            case 4089: // regnamespace
            case 4096: // regrole
            case 4191: // regcollation
                return true;
            default:
                return false;
        }
    }

    static Object decodeBinaryParam(byte[] bytes, int paramOid) {
        // BYTEA (OID 17): keep as raw bytes
        if (paramOid == 17) return bytes.clone();
        // Boolean (OID 16)
        if (paramOid == 16 && bytes.length == 1) return bytes[0] != 0 ? "t" : "f";
        // Int32 (OID 23) or explicit 4-byte int
        if ((paramOid == 23 || paramOid == 0) && bytes.length == 4) {
            return String.valueOf(readInt4(bytes, 0));
        }
        // An oid, and the registry types that are oids under another name, are four unsigned
        // bytes. Read as text instead they arrived as whatever those four bytes spelled.
        if (isOidLike(paramOid) && bytes.length == 4) {
            return String.valueOf(readInt4(bytes, 0) & 0xFFFFFFFFL);
        }
        // Int64 (OID 20) or explicit 8-byte long
        if ((paramOid == 20 || paramOid == 0) && bytes.length == 8) {
            return String.valueOf(readInt8(bytes, 0));
        }
        // Int16 (OID 21): 2-byte short
        if (paramOid == 21 && bytes.length == 2) {
            return String.valueOf((short) readInt2(bytes, 0));
        }
        // Float4 (OID 700): 4-byte float
        if (paramOid == 700 && bytes.length == 4) {
            return com.memgres.engine.PgFloatFormat.float4out(
                    Float.intBitsToFloat(readInt4(bytes, 0)));
        }
        // Float8 (OID 701): 8-byte double
        if (paramOid == 701 && bytes.length == 8) {
            return com.memgres.engine.PgFloatFormat.float8out(
                    Double.longBitsToDouble(readInt8(bytes, 0)));
        }
        // Numeric (OID 1700): PG binary numeric format
        if (paramOid == 1700 && bytes.length >= 8) {
            return decodeBinaryNumeric(bytes);
        }
        // Timestamp (OID 1114): 8-byte microseconds since 2000-01-01
        if (paramOid == 1114 && bytes.length == 8) {
            long microsSince2000 = readInt8(bytes, 0);
            LocalDateTime epoch = LocalDateTime.of(2000, 1, 1, 0, 0, 0);
            return written(epoch.plusNanos(microsSince2000 * 1000));
        }
        // Timestamptz (OID 1184): 8-byte microseconds since 2000-01-01 UTC
        if (paramOid == 1184 && bytes.length == 8) {
            long microsSince2000 = readInt8(bytes, 0);
            OffsetDateTime epoch = OffsetDateTime.of(2000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
            OffsetDateTime at = epoch.plusNanos(microsSince2000 * 1000);
            return written(at.toLocalDateTime()) + "+00";
        }
        // Date (OID 1082): 4-byte days since 2000-01-01
        if (paramOid == 1082 && bytes.length == 4) {
            int days = readInt4(bytes, 0);
            return LocalDate.of(2000, 1, 1).plusDays(days).toString();
        }
        // Time (OID 1083): 8-byte microseconds since midnight
        if (paramOid == 1083 && bytes.length == 8) {
            long micros = readInt8(bytes, 0);
            return written(LocalTime.ofNanoOfDay(micros * 1000));
        }
        // Interval (OID 1186): microseconds, then days, then months
        if (paramOid == 1186 && bytes.length == 16) {
            return new PgInterval(readInt4(bytes, 12), readInt4(bytes, 8),
                    readInt8(bytes, 0)).toString();
        }
        // Money (OID 790): 8 bytes of the smallest unit the locale counts in
        if (paramOid == 790 && bytes.length == 8) {
            return new com.memgres.engine.PgMoney(
                    BigDecimal.valueOf(readInt8(bytes, 0), 2)).toString();
        }
        // A tuple identifier (OID 27): the block, then the offset inside it
        if (paramOid == 27 && bytes.length == 6) {
            return "(" + (readInt4(bytes, 0) & 0xFFFFFFFFL) + "," + readInt2(bytes, 4) + ")";
        }
        // macaddr (OID 829): the six bytes of the address itself
        if (paramOid == 829 && bytes.length == 6) {
            StringBuilder mac = new StringBuilder();
            for (byte b : bytes) {
                if (mac.length() > 0) mac.append(':');
                mac.append(String.format("%02x", Integer.valueOf(b & 0xFF)));
            }
            return mac.toString();
        }
        // pg_lsn (OID 3220): one 64-bit position, written as two halves
        if (paramOid == 3220 && bytes.length == 8) {
            long lsn = readInt8(bytes, 0);
            return Long.toHexString(lsn >>> 32).toUpperCase(java.util.Locale.ROOT) + "/"
                    + Long.toHexString(lsn & 0xFFFFFFFFL).toUpperCase(java.util.Locale.ROOT);
        }
        // UUID (OID 2950): 16 bytes
        if (paramOid == 2950 && bytes.length == 16) {
            long msb = readInt8(bytes, 0);
            long lsb = readInt8(bytes, 8);
            return new UUID(msb, lsb).toString();
        }
        // Int4Array (OID 1007): PG binary array format
        if (paramOid == 1007 && bytes.length >= 12) {
            return decodeBinaryInt4Array(bytes);
        }
        // TextArray (OID 1009): PG binary array format
        if (paramOid == 1009 && bytes.length >= 12) {
            return decodeBinaryTextArray(bytes);
        }
        // JSONB (OID 3802): one format-version byte (always 1) followed by the JSON text.
        // Drivers that negotiate binary transfer (pgx, tokio-postgres, Npgsql) send jsonb
        // parameters in this form; read as text the version byte rode along and the json
        // input function answered "invalid input syntax for type json".
        if (paramOid == 3802 && bytes.length >= 1 && bytes[0] == 1) {
            return new String(bytes, 1, bytes.length - 1, StandardCharsets.UTF_8);
        }
        // name (OID 19): pq_sendstring appends one terminating NUL
        if (paramOid == 19) {
            int end = bytes.length;
            while (end > 0 && bytes[end - 1] == 0) end--;
            return new String(bytes, 0, end, StandardCharsets.UTF_8);
        }
        // int2vector (OID 22) / oidvector (OID 30): one-dimensional array binary (array_send)
        if (paramOid == 22 && bytes.length >= 20) {
            return decodeBinaryVector(bytes, 2);
        }
        if (paramOid == 30 && bytes.length >= 20) {
            return decodeBinaryVector(bytes, 4);
        }
        // Fallback: treat as text
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * A date or a time written the way the server writes one.
     *
     * <p>A value read out of a binary parameter is handed on as text, and the text has to be the
     * text the type prints: Java leaves out a zero seconds field and a zero fraction, so midnight
     * arrived as {@code 00:00} and the first of January as {@code 2000-01-01T00:00} — neither of
     * which is what PostgreSQL answers with, and neither of which is what the same value written
     * out by this server looks like.
     */
    private static String written(LocalDateTime value) {
        return value.toLocalDate() + " " + written(value.toLocalTime());
    }

    /** The same, for the time of day on its own. */
    private static String written(LocalTime value) {
        StringBuilder out = new StringBuilder();
        out.append(String.format("%02d:%02d:%02d", Integer.valueOf(value.getHour()),
                Integer.valueOf(value.getMinute()), Integer.valueOf(value.getSecond())));
        int micros = value.getNano() / 1000;
        if (micros != 0) {
            String fraction = String.format("%06d", Integer.valueOf(micros));
            while (fraction.endsWith("0")) fraction = fraction.substring(0, fraction.length() - 1);
            out.append('.').append(fraction);
        }
        return out.toString();
    }

    // ---- Decoding: binary COPY fields ----

    /**
     * Decode a binary COPY field into a string representation.
     *
     * <p>Whatever a type's binary form is, the field is read as that form and handed on as the
     * text the type's input function takes. Read as UTF-8 instead, a date arrived as four bytes
     * of a day count and the input function refused them with "invalid input syntax for type
     * date" — which is what PostgreSQL answers for text COPY fed binary data, and not what it
     * answers here.
     */
    static String decodeBinaryField(byte[] data, DataType type) {
        if (type == null) return new String(data, StandardCharsets.UTF_8);
        switch (type) {
            case BOOLEAN:
                requireFieldLength(data, 1);
                return data[0] == 1 ? "t" : "f";
            case SMALLINT:
            case SMALLSERIAL:
                requireFieldLength(data, 2);
                return Short.toString((short) readInt2(data, 0));
            case INTEGER:
            case SERIAL:
            case OID:
                requireFieldLength(data, 4);
                return Integer.toString(readInt4(data, 0));
            case BIGINT:
            case BIGSERIAL:
                requireFieldLength(data, 8);
                return Long.toString(readInt8(data, 0));
            case REAL:
                requireFieldLength(data, 4);
                return com.memgres.engine.PgFloatFormat.float4out(Float.intBitsToFloat(readInt4(data, 0)));
            case DOUBLE_PRECISION:
                requireFieldLength(data, 8);
                return com.memgres.engine.PgFloatFormat.float8out(Double.longBitsToDouble(readInt8(data, 0)));
            case UUID: {
                requireFieldLength(data, 16);
                long msb = readInt8(data, 0);
                long lsb = readInt8(data, 8);
                return new UUID(msb, lsb).toString();
            }
            case NUMERIC:
                return decodeBinaryNumeric(data);
            // A date is four bytes of days since 2000-01-01, with the two saturated values
            // PostgreSQL reserves for its infinities. Read as text, "2024-06-15" came in as
            // 0x00 0x00 ... and the date input function refused it.
            case DATE: {
                requireFieldLength(data, 4);
                int days = readInt4(data, 0);
                if (days == 0x7FFFFFFF) return "infinity";
                if (days == 0x80000000) return "-infinity";
                return LocalDate.of(2000, 1, 1).plusDays(days).toString();
            }
            // A timestamp is eight bytes of microseconds since 2000-01-01; its infinities are
            // the saturated 64-bit values. Written back in the form the type prints.
            case TIMESTAMP: {
                requireFieldLength(data, 8);
                long micros = readInt8(data, 0);
                if (micros == Long.MAX_VALUE) return "infinity";
                if (micros == Long.MIN_VALUE) return "-infinity";
                LocalDateTime epoch = LocalDateTime.of(2000, 1, 1, 0, 0, 0);
                return written(epoch.plusNanos(micros * 1000));
            }
            case TIMESTAMPTZ: {
                requireFieldLength(data, 8);
                long micros = readInt8(data, 0);
                if (micros == Long.MAX_VALUE) return "infinity";
                if (micros == Long.MIN_VALUE) return "-infinity";
                OffsetDateTime epoch = OffsetDateTime.of(2000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
                OffsetDateTime at = epoch.plusNanos(micros * 1000);
                return written(at.toLocalDateTime()) + "+00";
            }
            // A time is eight bytes of microseconds since midnight; a timetz carries four more
            // for the zone offset as PostgreSQL stores it (seconds west of UTC, negated).
            case TIME: {
                requireFieldLength(data, 8);
                return written(LocalTime.ofNanoOfDay(readInt8(data, 0) * 1000));
            }
            case TIMETZ: {
                requireFieldLength(data, 12);
                long micros = readInt8(data, 0);
                int offsetSecs = readInt4(data, 8);
                int totalSeconds = -offsetSecs;
                String sign = totalSeconds < 0 ? "-" : "+";
                int abs = Math.abs(totalSeconds);
                String zone = String.format("%s%02d:%02d", sign, abs / 3600, (abs % 3600) / 60);
                return written(LocalTime.ofNanoOfDay(micros * 1000)) + zone;
            }
            // An interval is microseconds, days, then months, in that order.
            case INTERVAL: {
                requireFieldLength(data, 16);
                return new PgInterval(readInt4(data, 12), readInt4(data, 8), readInt8(data, 0)).toString();
            }
            // Money is eight bytes of the smallest unit the locale counts in.
            case MONEY: {
                requireFieldLength(data, 8);
                return new com.memgres.engine.PgMoney(
                        BigDecimal.valueOf(readInt8(data, 0), 2)).toString();
            }
            // A bytea in binary form is the bytes themselves; the text input function takes
            // them back as the hex form it prints.
            case BYTEA: {
                StringBuilder hex = new StringBuilder(data.length * 2 + 2);
                hex.append("\\x");
                for (byte b : data) hex.append(String.format("%02x", Integer.valueOf(b & 0xFF)));
                return hex.toString();
            }
            // A jsonb in binary form is one format-version byte (always 1) followed by the JSON
            // text. Decoded whole, the version byte rode along and the json input function
            // answered "invalid input syntax for type json".
            case JSONB: {
                requireFieldLength(data, 1);
                if (data[0] != 1) {
                    throw new MemgresException("unsupported jsonb binary version "
                            + (data[0] & 0xFF), "22P04");
                }
                return new String(data, 1, data.length - 1, StandardCharsets.UTF_8);
            }
            case INET:
            case CIDR:
                return decodeBinaryInet(data, type == DataType.CIDR);
            case MACADDR: {
                requireFieldLength(data, 6);
                StringBuilder mac = new StringBuilder(17);
                for (int i = 0; i < 6; i++) {
                    if (i > 0) mac.append(':');
                    mac.append(String.format("%02x", Integer.valueOf(data[i] & 0xFF)));
                }
                return mac.toString();
            }
            case MACADDR8: {
                requireFieldLength(data, 8);
                StringBuilder mac8 = new StringBuilder(23);
                for (int i = 0; i < 8; i++) {
                    if (i > 0) mac8.append(':');
                    mac8.append(String.format("%02x", Integer.valueOf(data[i] & 0xFF)));
                }
                return mac8.toString();
            }
            case POINT: {
                requireFieldLength(data, 16);
                return "(" + f8(data, 0) + "," + f8(data, 8) + ")";
            }
            // A line is the three coefficients of Ax+By+C=0 in binary, which PostgreSQL
            // prints in braces.
            case LINE: {
                requireFieldLength(data, 24);
                return "{" + f8(data, 0) + "," + f8(data, 8) + "," + f8(data, 16) + "}";
            }
            case LSEG: {
                requireFieldLength(data, 32);
                return "[" + "(" + f8(data, 0) + "," + f8(data, 8) + "),"
                        + "(" + f8(data, 16) + "," + f8(data, 24) + ")]";
            }
            // A box arrives as its two corners, upper-right first, and prints in that order.
            case BOX: {
                requireFieldLength(data, 32);
                return "(" + f8(data, 0) + "," + f8(data, 8) + "),("
                        + f8(data, 16) + "," + f8(data, 24) + ")";
            }
            // A path is one closed flag byte, then the point count, then the points; the whole
            // list is wrapped in parens when closed and in brackets when open, each point in
            // parens the way PostgreSQL prints them.
            case PATH: {
                requireFieldLength(data, 1);
                boolean closed = data[0] == 1;
                java.nio.ByteBuffer pb = java.nio.ByteBuffer.wrap(data, 1, data.length - 1);
                int n = pb.getInt();
                StringBuilder path = new StringBuilder(closed ? "(" : "[");
                for (int i = 0; i < n; i++) {
                    if (i > 0) path.append(',');
                    double x = Double.longBitsToDouble(pb.getLong());
                    double y = Double.longBitsToDouble(pb.getLong());
                    path.append("(").append(
                            com.memgres.engine.PgFloatFormat.float8out(x))
                            .append(",").append(
                            com.memgres.engine.PgFloatFormat.float8out(y))
                            .append(")");
                }
                return path.append(closed ? ")" : "]").toString();
            }
            // A polygon is just its point count and the points, printed in parens.
            case POLYGON: {
                requireFieldLength(data, 4);
                java.nio.ByteBuffer pb = java.nio.ByteBuffer.wrap(data);
                int n = pb.getInt();
                StringBuilder poly = new StringBuilder();
                for (int i = 0; i < n; i++) {
                    if (i > 0) poly.append(',');
                    double x = Double.longBitsToDouble(pb.getLong());
                    double y = Double.longBitsToDouble(pb.getLong());
                    poly.append("(").append(
                            com.memgres.engine.PgFloatFormat.float8out(x))
                            .append(",").append(
                            com.memgres.engine.PgFloatFormat.float8out(y))
                            .append(")");
                }
                return poly.toString();
            }
            case CIRCLE: {
                requireFieldLength(data, 24);
                return "<(" + f8(data, 0) + "," + f8(data, 8) + "),"
                        + f8(data, 16) + ">";
            }
            // A bit string is a four-byte bit length then the bits themselves, most significant
            // first. The bits start at byte 4, not byte 1: reading from 1 sampled the length
            // field's own tail bytes and every synced bit string arrived all zeros.
            case BIT:
            case VARBIT: {
                requireFieldLength(data, 4);
                int bitLen = readInt4(data, 0);
                if (bitLen < 0) throw new MemgresException("malformed binary bit string", "22P04");
                if (bitLen > 0) {
                    requireFieldLength(data, 4 + (bitLen + 7) / 8);
                }
                StringBuilder bits = new StringBuilder(bitLen);
                for (int i = 0; i < bitLen; i++) {
                    int b = data[4 + i / 8] & 0xFF;
                    bits.append(((b >> (7 - (i % 8))) & 1) == 1 ? '1' : '0');
                }
                return bits.toString();
            }
            case INT4RANGE:
            case INT8RANGE:
            case NUMRANGE:
            case DATERANGE:
            case TSRANGE:
            case TSTZRANGE:
                return decodeBinaryRange(data, rangeElementType(type));
            // A name arrives through pq_sendstring: the value bytes plus one terminating NUL.
            // Decoded whole, the NUL rode into the stored value and every later comparison
            // against a plain string missed.
            case NAME: {
                int end = data.length;
                while (end > 0 && data[end - 1] == 0) end--;
                return new String(data, 0, end, StandardCharsets.UTF_8);
            }
            // int2vector/oidvector travel in one-dimensional array binary form (array_send),
            // but PostgreSQL prints them space-separated without braces, so render that form.
            case INT2VECTOR:
                return decodeBinaryVector(data, 2);
            case OIDVECTOR:
                return decodeBinaryVector(data, 4);
            case BOOL_ARRAY:
            case INT2_ARRAY:
            case INT4_ARRAY:
            case INT8_ARRAY:
            case FLOAT4_ARRAY:
            case FLOAT8_ARRAY:
            case NUMERIC_ARRAY:
            case TEXT_ARRAY:
            case VARCHAR_ARRAY:
            case CHAR_ARRAY:
            case NAME_ARRAY:
            case DATE_ARRAY:
            case TIMESTAMP_ARRAY:
            case TIMESTAMPTZ_ARRAY:
            case TIME_ARRAY:
            case TIMETZ_ARRAY:
            case UUID_ARRAY:
            case BYTEA_ARRAY:
            case JSON_ARRAY:
            case JSONB_ARRAY:
            case INET_ARRAY:
            case INTERVAL_ARRAY:
            case CIDR_ARRAY:
            case POINT_ARRAY:
            case BIT_ARRAY:
            case VARBIT_ARRAY:
            case OID_ARRAY:
                return decodeBinaryArray(data);
            default:
                return new String(data, StandardCharsets.UTF_8);
        }
    }

    /**
     * The refusal PostgreSQL raises when a field's binary form is shorter than its type: the
     * stream is malformed COPY data, and it names the type's length, not the value it hoped for.
     */
    private static void requireFieldLength(byte[] data, int needed) {
        if (data.length < needed) {
            throw new MemgresException("insufficient data left in message", "22P04");
        }
    }

    /** A double in wire form printed the way PostgreSQL prints one. */
    private static String f8(byte[] data, int off) {
        requireFieldLength(data, off + 8);
        return com.memgres.engine.PgFloatFormat.float8out(
                Double.longBitsToDouble(readInt8(data, off)));
    }

    /**
     * An inet or cidr is family, bits, a redundant is-cidr byte, an address-length byte, then
     * the address. The family reuses the socket constants: 2 is IPv4 and 3 is IPv6, which is
     * why reading 1 as v4 turned every v4 address into a hex v6 string. A cidr always prints
     * its netmask; an inet only when the address is not a bare host.
     */
    private static String decodeBinaryInet(byte[] data, boolean cidr) {
        requireFieldLength(data, 5);
        int family = data[0] & 0xFF;
        int bits = data[1] & 0xFF;
        int addrLen = data[3] & 0xFF;
        byte[] addr = new byte[16];
        System.arraycopy(data, 4, addr, 0, Math.min(16, Math.min(addrLen, data.length - 4)));
        String ip;
        int maxBits;
        if (family == 2) {
            ip = (addr[0] & 0xFF) + "." + (addr[1] & 0xFF) + "." + (addr[2] & 0xFF)
                    + "." + (addr[3] & 0xFF);
            maxBits = 32;
        } else {
            try {
                ip = java.net.InetAddress.getByAddress(addr).getHostAddress();
            } catch (Exception e) {
                throw new MemgresException("invalid inet binary data", "22P04");
            }
            maxBits = 128;
        }
        if (cidr || bits != maxBits) ip += "/" + bits;
        return ip;
    }

    /** The element type a range type is built over. */
    private static DataType rangeElementType(DataType range) {
        switch (range) {
            case INT4RANGE: return DataType.INTEGER;
            case INT8RANGE: return DataType.BIGINT;
            case NUMRANGE: return DataType.NUMERIC;
            case DATERANGE: return DataType.DATE;
            case TSRANGE: return DataType.TIMESTAMP;
            case TSTZRANGE: return DataType.TIMESTAMPTZ;
            default: throw new MemgresException("not a range type: " + range, "22P04");
        }
    }

    /**
     * A range is one flag byte: bit 0x01 empty, 0x02 lower-inclusive, 0x04 upper-inclusive,
     * 0x08 lower-infinite, 0x10 upper-infinite, 0x20/0x40 lower/upper null. When a bound is
     * neither infinite nor null it follows as an int32 length plus the element in binary form.
     */
    private static String decodeBinaryRange(byte[] data, DataType elem) {
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(data);
        int flags = buf.get() & 0xFF;
        if ((flags & 0x01) != 0) return "empty";
        String lo = "";
        if ((flags & 0x08) == 0 && (flags & 0x20) == 0) lo = readRangeValue(buf, elem);
        String hi = "";
        if ((flags & 0x10) == 0 && (flags & 0x40) == 0) hi = readRangeValue(buf, elem);
        return ((flags & 0x02) != 0 ? "[" : "(") + lo + "," + hi + ((flags & 0x04) != 0 ? "]" : ")");
    }

    /** One bound value: an int32 length then the element in its binary form. */
    private static String readRangeValue(java.nio.ByteBuffer buf, DataType elem) {
        int len = buf.getInt();
        byte[] v = new byte[len];
        buf.get(v);
        return decodeBinaryField(v, elem);
    }

    /**
     * The generic PG binary array: ndim, a has-null flag, the element oid, then per dimension
     * a length and a lower bound, then every element as an int32 length (or -1 for null) plus
     * its binary value. Elements print the way PostgreSQL prints them: numbers, booleans and
     * datetimes bare, everything else double-quoted.
     */
    private static String decodeBinaryArray(byte[] data) {
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(data);
        int ndim = buf.getInt();
        if (ndim == 0) return "{}";
        buf.getInt(); // hasnull flag
        DataType elem = DataType.fromOid(buf.getInt());
        int[] dims = new int[ndim];
        int total = 1;
        for (int i = 0; i < ndim; i++) {
            dims[i] = buf.getInt();
            buf.getInt(); // lower bound
            total *= dims[i];
        }
        String[] elems = new String[total];
        for (int i = 0; i < total; i++) {
            int len = buf.getInt();
            if (len == -1) {
                elems[i] = null;
            } else {
                byte[] v = new byte[len];
                buf.get(v);
                elems[i] = decodeBinaryField(v, elem);
            }
        }
        int[] pos = new int[1];
        return arrayLiteral(elems, dims, 0, pos, elem);
    }

    private static String arrayLiteral(String[] elems, int[] dims, int dim, int[] pos, DataType elem) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < dims[dim]; i++) {
            if (dim == dims.length - 1) {
                String v = elems[pos[0]++];
                if (v == null) {
                    sb.append("NULL");
                } else if (bareArrayElement(elem)) {
                    sb.append(v);
                } else {
                    sb.append('"').append(v.replace("\\", "\\\\").replace("\"", "\\\""))
                            .append('"');
                }
            } else {
                sb.append(arrayLiteral(elems, dims, dim + 1, pos, elem));
            }
            if (i < dims[dim] - 1) sb.append(',');
        }
        return sb.append('}').toString();
    }

    /** Types PostgreSQL prints bare inside array literals: numeric, boolean, datetime. */
    private static boolean bareArrayElement(DataType t) {
        switch (t) {
            case SMALLINT: case INTEGER: case BIGINT: case REAL: case DOUBLE_PRECISION:
            case NUMERIC: case BOOLEAN: case OID:
            case DATE: case TIMESTAMP: case TIMESTAMPTZ: case TIME: case TIMETZ:
                return true;
            default:
                return false;
        }
    }

    // ---- Decoding: binary numeric ----

    /** Decode PG binary numeric format into a string representation. */
    static String decodeBinaryNumeric(byte[] bytes) {
        int offset = 0;
        int ndigits = readInt2(bytes, offset) & 0xFFFF; offset += 2;
        int weight = (short) readInt2(bytes, offset); offset += 2;
        int sign = readInt2(bytes, offset) & 0xFFFF; offset += 2;
        int dscale = readInt2(bytes, offset) & 0xFFFF; offset += 2;

        if (sign == 0xC000) return "NaN";
        if (ndigits == 0) {
            if (dscale == 0) return "0";
            return "0." + Strs.repeat("0", dscale);
        }

        int[] digits = new int[ndigits];
        for (int i = 0; i < ndigits; i++) {
            digits[i] = readInt2(bytes, offset) & 0xFFFF;
            offset += 2;
        }

        StringBuilder sb = new StringBuilder();
        if (sign == 0x4000) sb.append('-');

        int intGroups = weight + 1;
        for (int i = 0; i < intGroups; i++) {
            int d = (i < ndigits) ? digits[i] : 0;
            if (i == 0) sb.append(d);
            else sb.append(String.format("%04d", d));
        }
        if (intGroups <= 0) sb.append('0');

        if (dscale > 0) {
            sb.append('.');
            int fracDigitsWritten = 0;
            // When weight < -1, there are leading zero groups before the first digit.
            // E.g. weight=-2 means 1 group of "0000" padding before digits[0].
            int leadingZeroGroups = Math.max(-intGroups, 0);
            for (int z = 0; z < leadingZeroGroups && fracDigitsWritten < dscale; z++) {
                for (int j = 0; j < 4 && fracDigitsWritten < dscale; j++) {
                    sb.append('0');
                    fracDigitsWritten++;
                }
            }
            for (int i = Math.max(intGroups, 0); i < ndigits && fracDigitsWritten < dscale; i++) {
                String group = String.format("%04d", digits[i]);
                for (int j = 0; j < 4 && fracDigitsWritten < dscale; j++) {
                    sb.append(group.charAt(j));
                    fracDigitsWritten++;
                }
            }
            while (fracDigitsWritten < dscale) {
                sb.append('0');
                fracDigitsWritten++;
            }
        }

        return sb.toString();
    }

    // ---- Decoding: binary arrays ----

    private static String decodeBinaryInt4Array(byte[] bytes) {
        // A binary parameter is client-supplied: a negative element count or element length used
        // to leave the loop offset unchanged (or walk off the array), spinning forever or
        // throwing an index error out of Bind. Bound every count against the bytes actually sent.
        if (bytes.length < 20) throw badBinaryArray();
        int offset = 0;
        int ndim = readInt4(bytes, offset); offset += 4;
        offset += 4; // flags
        offset += 4; // element OID
        if (ndim < 0 || ndim > 1) throw badBinaryArray(); // this decoder emits one dimension only
        if (ndim == 0) return "{}";
        if (bytes.length - offset < 8) throw badBinaryArray();
        int nelems = readInt4(bytes, offset); offset += 4;
        offset += 4; // lower bound
        if (nelems < 0 || nelems > (bytes.length - offset) / 4) throw badBinaryArray();
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < nelems; i++) {
            if (i > 0) sb.append(',');
            if (bytes.length - offset < 4) throw badBinaryArray();
            int len = readInt4(bytes, offset); offset += 4;
            if (len == -1) {
                sb.append("NULL");
            } else {
                if (len != 4 || bytes.length - offset < 4) throw badBinaryArray();
                int val = readInt4(bytes, offset); offset += 4;
                sb.append(val);
            }
        }
        sb.append('}');
        return sb.toString();
    }

    private static String decodeBinaryTextArray(byte[] bytes) {
        // As with int4[], the counts and lengths come from the client. Without these checks a
        // negative length fed new String() an out-of-range bound and a huge one walked off the
        // array; both escaped Bind as raw Java exceptions.
        if (bytes.length < 20) throw badBinaryArray();
        int offset = 0;
        int ndim = readInt4(bytes, offset); offset += 4;
        offset += 4; // flags
        offset += 4; // element OID
        if (ndim < 0 || ndim > 1) throw badBinaryArray();
        if (ndim == 0) return "{}";
        if (bytes.length - offset < 8) throw badBinaryArray();
        int nelems = readInt4(bytes, offset); offset += 4;
        offset += 4; // lower bound
        if (nelems < 0 || nelems > (bytes.length - offset) / 4) throw badBinaryArray();
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < nelems; i++) {
            if (i > 0) sb.append(',');
            if (bytes.length - offset < 4) throw badBinaryArray();
            int len = readInt4(bytes, offset); offset += 4;
            if (len == -1) {
                sb.append("NULL");
            } else {
                if (len < 0 || len > bytes.length - offset) throw badBinaryArray();
                String elem = new String(bytes, offset, len, StandardCharsets.UTF_8);
                sb.append('"').append(elem.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
                offset += len;
            }
        }
        sb.append('}');
        return sb.toString();
    }

    /** The SQLSTATE and wording PostgreSQL uses when a binary array's shape is not readable. */
    private static MemgresException badBinaryArray() {
        return new MemgresException("malformed binary array value", "22P02");
    }

    /**
     * int2vector/oidvector binary: oidvectorsend/int2vectorsend delegate to array_send, so the
     * payload is the one-dimensional array header (ndim, flags, element OID, one dim + lower
     * bound) followed by elements that each carry their own 4-byte length prefix. PostgreSQL
     * prints these types space-separated without braces, so the text handed to the input
     * function is that form.
     */
    private static String decodeBinaryVector(byte[] data, int elemWidth) {
        if (data.length < 20) throw badBinaryArray();
        int offset = 0;
        int ndim = readInt4(data, offset); offset += 4;
        offset += 4; // flags
        offset += 4; // element OID
        if (ndim != 0 && ndim != 1) throw badBinaryArray();
        if (ndim == 0) return "";
        if (data.length - offset < 8) throw badBinaryArray();
        int n = readInt4(data, offset); offset += 4;
        offset += 4; // lower bound
        if (n < 0 || n > (data.length - offset) / (4 + elemWidth)) throw badBinaryArray();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(' ');
            if (data.length - offset < 4) throw badBinaryArray();
            int elen = readInt4(data, offset); offset += 4;
            if (elen != elemWidth || data.length - offset < elemWidth) throw badBinaryArray();
            int v = elemWidth == 4 ? readInt4(data, offset) : (short) readInt2(data, offset);
            offset += elemWidth;
            sb.append(v);
        }
        return sb.toString();
    }

    // ---- Encoding: binary values for DataRow (writes to ByteBuf) ----

    /**
     * Write a non-null column value in PG binary format to a ByteBuf (for DataRow messages).
     *
     * <p>Array-typed table columns carry their element type in {@link Column#getArrayElementType()}
     * while {@link Column#getType()} is (for most element types) the scalar element type, not an
     * array {@code DataType}. Routing on the element type here lets every array column — not just
     * the two whose {@code getType()} happens to be {@code _int4}/{@code _text} — emit a proper
     * binary array, which is what pgjdbc demands once it has requested binary for the field.
     */
    static void writeBinaryValue(ByteBuf buf, Object val, Column col) {
        if (col != null) {
            DataType elem = col.getArrayElementType();
            if (elem != null && elem != DataType.ENUM) {
                int savedWriterIndex = buf.writerIndex();
                try {
                    byte[] arr = encodeBinaryArrayTyped(val, elem.getOid(), elem);
                    buf.writeInt(arr.length);
                    buf.writeBytes(arr);
                    return;
                } catch (Exception e) {
                    buf.writerIndex(savedWriterIndex);
                    writeTextFallback(buf, val);
                    return;
                }
            }
            writeBinaryValue(buf, val, col.getType());
            return;
        }
        writeBinaryValue(buf, val, (DataType) null);
    }

    /**
     * Write a non-null value in PG binary format to a ByteBuf (for DataRow messages).
     * Writes the 4-byte length prefix followed by the encoded value.
     */
    static void writeBinaryValue(ByteBuf buf, Object val, DataType type) {
        int savedWriterIndex = buf.writerIndex();
        try {
            if (type == null) type = DataType.TEXT;
            switch (type) {
                case BOOLEAN: {
                    buf.writeInt(1);
                    boolean b = val instanceof Boolean ? ((Boolean) val) : Boolean.parseBoolean(val.toString());
                    buf.writeByte(b ? 1 : 0);
                    break;
                }
                case SMALLINT: {
                    buf.writeInt(2);
                    short s = val instanceof Number ? ((Number) val).shortValue() : Short.parseShort(val.toString());
                    buf.writeShort(s);
                    break;
                }
                case INTEGER:
                case SERIAL:
                case OID: {
                    buf.writeInt(4);
                    int iv = val instanceof Number ? ((Number) val).intValue() : Integer.parseInt(val.toString());
                    buf.writeInt(iv);
                    break;
                }
                case BIGINT:
                case BIGSERIAL: {
                    buf.writeInt(8);
                    long lv = val instanceof Number ? ((Number) val).longValue() : Long.parseLong(val.toString());
                    buf.writeLong(lv);
                    break;
                }
                case REAL: {
                    buf.writeInt(4);
                    float fv = val instanceof Number ? ((Number) val).floatValue() : Float.parseFloat(val.toString());
                    buf.writeInt(Float.floatToIntBits(fv));
                    break;
                }
                case DOUBLE_PRECISION: {
                    buf.writeInt(8);
                    double dv = val instanceof Number ? ((Number) val).doubleValue() : Double.parseDouble(val.toString());
                    buf.writeLong(Double.doubleToLongBits(dv));
                    break;
                }
                case TIMESTAMP: {
                    String tsStr = val instanceof String ? ((String) val).trim()
                                 : val instanceof LocalDateTime ? null : val.toString().trim();
                    // PG 'infinity'/'-infinity' -> Long.MAX_VALUE / Long.MIN_VALUE sentinels.
                    // Memgres may carry these as the "infinity" text form OR as the saturated
                    // LocalDateTime sentinels (9999-12-31.. / 4713-01-01 BC); computing micros
                    // from the latter overflows Duration.toNanos(), so intercept both.
                    if ("infinity".equalsIgnoreCase(tsStr)
                            || TypeCoercion.TIMESTAMP_INFINITY.equals(val)) {
                        buf.writeInt(8); buf.writeLong(Long.MAX_VALUE); break;
                    } else if ("-infinity".equalsIgnoreCase(tsStr)
                            || TypeCoercion.TIMESTAMP_NEG_INFINITY.equals(val)) {
                        buf.writeInt(8); buf.writeLong(Long.MIN_VALUE); break;
                    }
                    buf.writeInt(8);
                    LocalDateTime dt;
                    if (val instanceof LocalDateTime) dt = ((LocalDateTime) val);
                    else dt = LocalDateTime.parse(tsStr.replace(' ', 'T'));
                    LocalDateTime epoch = LocalDateTime.of(2000, 1, 1, 0, 0, 0);
                    long micros = Duration.between(epoch, dt).toNanos() / 1000;
                    buf.writeLong(micros);
                    break;
                }
                case TIMESTAMPTZ: {
                    String tstzStr = val instanceof String ? ((String) val).trim()
                                   : val instanceof OffsetDateTime ? null : val.toString().trim();
                    boolean sentinelPos = val instanceof OffsetDateTime
                            && TypeCoercion.TIMESTAMP_INFINITY.equals(((OffsetDateTime) val).toLocalDateTime());
                    boolean sentinelNeg = val instanceof OffsetDateTime
                            && TypeCoercion.TIMESTAMP_NEG_INFINITY.equals(((OffsetDateTime) val).toLocalDateTime());
                    if ("infinity".equalsIgnoreCase(tstzStr) || sentinelPos) {
                        buf.writeInt(8); buf.writeLong(Long.MAX_VALUE); break;
                    } else if ("-infinity".equalsIgnoreCase(tstzStr) || sentinelNeg) {
                        buf.writeInt(8); buf.writeLong(Long.MIN_VALUE); break;
                    }
                    buf.writeInt(8);
                    OffsetDateTime odt;
                    if (val instanceof OffsetDateTime) odt = ((OffsetDateTime) val);
                    else odt = OffsetDateTime.parse(tstzStr);
                    OffsetDateTime epochOdt = OffsetDateTime.of(2000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
                    long micros = Duration.between(epochOdt, odt).toNanos() / 1000;
                    buf.writeLong(micros);
                    break;
                }
                case DATE: {
                    String dateStr = val instanceof String ? ((String) val).trim()
                                   : val instanceof LocalDate ? null : val.toString().trim();
                    if ("infinity".equalsIgnoreCase(dateStr)) {
                        buf.writeInt(4); buf.writeInt(0x7FFFFFFF); break;
                    } else if ("-infinity".equalsIgnoreCase(dateStr)) {
                        buf.writeInt(4); buf.writeInt(0x80000000); break;
                    }
                    buf.writeInt(4);
                    LocalDate ld;
                    if (val instanceof LocalDate) ld = ((LocalDate) val);
                    else ld = parseDateMaybeBc(dateStr);
                    int days = (int) java.time.temporal.ChronoUnit.DAYS.between(
                            LocalDate.of(2000, 1, 1), ld);
                    buf.writeInt(days);
                    break;
                }
                case TIME: {
                    buf.writeInt(8);
                    LocalTime lt;
                    if (val instanceof LocalTime) lt = ((LocalTime) val);
                    else lt = LocalTime.parse(val.toString().trim());
                    buf.writeLong(lt.toNanoOfDay() / 1000);
                    break;
                }
                case UUID: {
                    buf.writeInt(16);
                    UUID uuid;
                    if (val instanceof UUID) uuid = ((UUID) val);
                    else uuid = UUID.fromString(val.toString());
                    buf.writeLong(uuid.getMostSignificantBits());
                    buf.writeLong(uuid.getLeastSignificantBits());
                    break;
                }
                case NUMERIC:
                case MONEY: {
                    // Handle NaN: PG sends sign=0xC000
                    String numStr = val.toString();
                    if ("NaN".equalsIgnoreCase(numStr) || (val instanceof Double && ((Double) val).isNaN())
                            || (val instanceof Float && ((Float) val).isNaN())) {
                        buf.writeInt(8);
                        buf.writeShort(0); // ndigits
                        buf.writeShort(0); // weight
                        buf.writeShort(0xC000); // sign = NaN
                        buf.writeShort(0); // dscale
                        break;
                    }
                    BigDecimal bd;
                    if (val instanceof BigDecimal) bd = ((BigDecimal) val);
                    else if (val instanceof Number) bd = BigDecimal.valueOf(((Number) val).doubleValue());
                    else bd = new BigDecimal(numStr);
                    encodeBinaryNumericToBuf(buf, bd);
                    break;
                }
                case BYTEA: {
                    // Send raw bytes in binary format (not hex-encoded)
                    byte[] raw;
                    if (val instanceof byte[]) {
                        raw = (byte[]) val;
                    } else {
                        raw = val.toString().getBytes(StandardCharsets.UTF_8);
                    }
                    buf.writeInt(raw.length);
                    buf.writeBytes(raw);
                    break;
                }
                case BOX: {
                    // PG binary box: 4 float8 values = 32 bytes (high.x, high.y, low.x, low.y)
                    String s = val.toString().trim();
                    // Parse "(x1,y1),(x2,y2)" format
                    String cleaned = s.replaceAll("[()]", "");
                    String[] parts = cleaned.split(",");
                    double x1 = Double.parseDouble(parts[0].trim());
                    double y1 = Double.parseDouble(parts[1].trim());
                    double x2 = Double.parseDouble(parts[2].trim());
                    double y2 = Double.parseDouble(parts[3].trim());
                    // PG normalizes: high = max coords, low = min coords
                    double hx = Math.max(x1, x2), hy = Math.max(y1, y2);
                    double lx = Math.min(x1, x2), ly = Math.min(y1, y2);
                    buf.writeInt(32);
                    buf.writeLong(Double.doubleToLongBits(hx));
                    buf.writeLong(Double.doubleToLongBits(hy));
                    buf.writeLong(Double.doubleToLongBits(lx));
                    buf.writeLong(Double.doubleToLongBits(ly));
                    break;
                }
                case POINT: {
                    // PG binary point: 2 float8 values = 16 bytes (x, y)
                    String s = val.toString().trim();
                    String cleaned = s.replaceAll("[()]", "");
                    String[] parts = cleaned.split(",");
                    double x = Double.parseDouble(parts[0].trim());
                    double y = Double.parseDouble(parts[1].trim());
                    buf.writeInt(16);
                    buf.writeLong(Double.doubleToLongBits(x));
                    buf.writeLong(Double.doubleToLongBits(y));
                    break;
                }
                case TIMETZ: {
                    // PG binary timetz: 8 bytes microseconds + 4 bytes UTC offset (seconds, negated)
                    String s = val.toString().trim();
                    OffsetTime ot;
                    if (val instanceof OffsetTime) {
                        ot = (OffsetTime) val;
                    } else {
                        // Normalize PG-style offset (e.g. +00, -05) to ISO format (+00:00, -05:00)
                        String normalized = s.replaceAll("([+-])(\\d{2})$", "$1$2:00")
                                              .replaceAll("([+-])(\\d)$", "$10$2:00");
                        ot = OffsetTime.parse(normalized);
                    }
                    long micros = ot.toLocalTime().toNanoOfDay() / 1000;
                    // PG stores offset as negated seconds from UTC (positive = west of Greenwich)
                    int offsetSecs = -ot.getOffset().getTotalSeconds();
                    buf.writeInt(12);
                    buf.writeLong(micros);
                    buf.writeInt(offsetSecs);
                    break;
                }
                case MACADDR: {
                    // PG binary macaddr: 6 bytes
                    buf.writeInt(6);
                    if (val instanceof com.memgres.engine.MacaddrValue) {
                        buf.writeBytes(((com.memgres.engine.MacaddrValue) val).getBytesRef());
                    } else {
                        String s = val.toString().trim();
                        String[] octets = s.split(":");
                        for (int i = 0; i < 6; i++) {
                            buf.writeByte(Integer.parseInt(octets[i], 16));
                        }
                    }
                    break;
                }
                case MACADDR8: {
                    // PG binary macaddr8: 8 bytes
                    buf.writeInt(8);
                    if (val instanceof com.memgres.engine.Macaddr8Value) {
                        buf.writeBytes(((com.memgres.engine.Macaddr8Value) val).getBytesRef());
                    } else {
                        String s = val.toString().trim();
                        String[] octets = s.split(":");
                        for (int i = 0; i < 8; i++) {
                            buf.writeByte(Integer.parseInt(octets[i], 16));
                        }
                    }
                    break;
                }
                case JSONB: {
                    // jsonb's binary form is the format version byte (1) followed by the JSON
                    // text -- the version byte is part of the value, so the length prefix is
                    // one longer than the text. Missing it made every jsonb binary value two
                    // bytes short of what PostgreSQL sends and unreadable to the reader.
                    byte[] json = PgWireValueFormatter.formatValue(val, null).getBytes(StandardCharsets.UTF_8);
                    buf.writeInt(json.length + 1);
                    buf.writeByte(1);
                    buf.writeBytes(json);
                    break;
                }
                default: {
                    // Array DataTypes (used by array-typed expression columns, whose getType() is
                    // the _xxx array type rather than the element type). Encode each element in
                    // binary keyed off the element OID/type.
                    DataType elemType = arrayElementDataType(type);
                    if (elemType != null) {
                        byte[] arr = encodeBinaryArrayTyped(val, elemType.getOid(), elemType);
                        buf.writeInt(arr.length);
                        buf.writeBytes(arr);
                        break;
                    }
                    writeTextFallback(buf, val);
                    break;
                }
            }
        } catch (Exception e) {
            // Reset to before the failed encoding attempt to avoid mis-framing
            buf.writerIndex(savedWriterIndex);
            // Fall back to text encoding
            writeTextFallback(buf, val);
        }
    }

    /** Write a value's text form with its 4-byte length prefix (used as a binary-encoding fallback). */
    private static void writeTextFallback(ByteBuf buf, Object val) {
        String text = PgWireValueFormatter.formatValue(val, null);
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        buf.writeInt(bytes.length);
        buf.writeBytes(bytes);
    }

    /** Element {@link DataType} for an array {@code DataType}, or null if the type is not an array. */
    static DataType arrayElementDataType(DataType arrayType) {
        if (arrayType == null) return null;
        switch (arrayType) {
            case BOOL_ARRAY: return DataType.BOOLEAN;
            case INT2_ARRAY: return DataType.SMALLINT;
            case INT4_ARRAY: return DataType.INTEGER;
            case INT8_ARRAY: return DataType.BIGINT;
            case FLOAT4_ARRAY: return DataType.REAL;
            case FLOAT8_ARRAY: return DataType.DOUBLE_PRECISION;
            case NUMERIC_ARRAY: return DataType.NUMERIC;
            case TEXT_ARRAY: return DataType.TEXT;
            case VARCHAR_ARRAY: return DataType.VARCHAR;
            case CHAR_ARRAY: return DataType.CHAR;
            case NAME_ARRAY: return DataType.NAME;
            case DATE_ARRAY: return DataType.DATE;
            case TIMESTAMP_ARRAY: return DataType.TIMESTAMP;
            case TIMESTAMPTZ_ARRAY: return DataType.TIMESTAMPTZ;
            case TIME_ARRAY: return DataType.TIME;
            case TIMETZ_ARRAY: return DataType.TIMETZ;
            case UUID_ARRAY: return DataType.UUID;
            case BYTEA_ARRAY: return DataType.BYTEA;
            case INTERVAL_ARRAY: return DataType.INTERVAL;
            case JSON_ARRAY: return DataType.JSON;
            case JSONB_ARRAY: return DataType.JSONB;
            case INET_ARRAY: return DataType.INET;
            default: return null;
        }
    }

    /**
     * Parse a date string that may carry a PG-style " BC" era suffix into a proleptic-Gregorian
     * {@link LocalDate}. Memgres stores BC dates as "YYYY-MM-DD BC" with a positive year, whereas
     * java.time uses proleptic years (1 BC == year 0, 2 BC == year -1, ...). Converting here lets
     * BC dates encode as a normal 4-byte day count instead of falling back to unreadable text.
     */
    static LocalDate parseDateMaybeBc(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.toUpperCase(java.util.Locale.ROOT).endsWith(" BC")) {
            String datePart = t.substring(0, t.length() - 3).trim();
            LocalDate d = LocalDate.parse(datePart);
            return d.withYear(1 - d.getYear());
        }
        return LocalDate.parse(t);
    }

    // ---- Encoding: binary values for COPY (returns byte[]) ----

    /** Encode a non-null value into PG binary format based on column type. Returns byte[]. */
    static byte[] encodeBinaryValue(Object val, DataType type) {
        if (type == null) type = DataType.TEXT;
        switch (type) {
            case BOOLEAN: {
                boolean b = (val instanceof Boolean) ? ((Boolean) val)
                        : ("t".equalsIgnoreCase(val.toString()) || "true".equalsIgnoreCase(val.toString()));
                return new byte[]{b ? (byte) 1 : (byte) 0};
            }
            case SMALLINT:
            case SMALLSERIAL: {
                short s = (val instanceof Number) ? ((Number) val).shortValue() : Short.parseShort(val.toString());
                return new byte[]{(byte) (s >> 8), (byte) s};
            }
            case INTEGER:
            case SERIAL:
            case OID: {
                int v = (val instanceof Number) ? ((Number) val).intValue() : Integer.parseInt(val.toString());
                return intToBytes(v);
            }
            case BIGINT:
            case BIGSERIAL: {
                long v = (val instanceof Number) ? ((Number) val).longValue() : Long.parseLong(val.toString());
                return longToBytes(v);
            }
            case REAL: {
                float f = (val instanceof Number) ? ((Number) val).floatValue() : Float.parseFloat(val.toString());
                return intToBytes(Float.floatToIntBits(f));
            }
            case DOUBLE_PRECISION: {
                double d = (val instanceof Number) ? ((Number) val).doubleValue() : Double.parseDouble(val.toString());
                return longToBytes(Double.doubleToLongBits(d));
            }
            case NUMERIC:
                return encodeBinaryNumericToBytes(val);
            case UUID: {
                UUID uuid = (val instanceof UUID) ? ((UUID) val) : UUID.fromString(val.toString());
                byte[] b = new byte[16];
                long msb = uuid.getMostSignificantBits();
                long lsb = uuid.getLeastSignificantBits();
                for (int i = 0; i < 8; i++) {
                    b[i] = (byte) (msb >> (56 - i * 8));
                    b[i + 8] = (byte) (lsb >> (56 - i * 8));
                }
                return b;
            }
            case DATE: {
                LocalDate d = (val instanceof LocalDate) ? ((LocalDate) val) : LocalDate.parse(val.toString());
                int days = (int) (d.toEpochDay() - LocalDate.of(2000, 1, 1).toEpochDay());
                return intToBytes(days);
            }
            case TIME: {
                LocalTime t = (val instanceof LocalTime) ? ((LocalTime) val) : LocalTime.parse(val.toString());
                long micros = t.toNanoOfDay() / 1000;
                return longToBytes(micros);
            }
            case TIMESTAMP: {
                LocalDateTime dt = (val instanceof LocalDateTime) ? ((LocalDateTime) val) : LocalDateTime.parse(val.toString());
                long micros = Duration.between(LocalDateTime.of(2000, 1, 1, 0, 0, 0), dt).getSeconds() * 1_000_000L
                        + dt.getNano() / 1000;
                return longToBytes(micros);
            }
            case TIMESTAMPTZ: {
                OffsetDateTime odt = (val instanceof OffsetDateTime) ? ((OffsetDateTime) val) : OffsetDateTime.parse(val.toString());
                OffsetDateTime utc = odt.withOffsetSameInstant(ZoneOffset.UTC);
                long micros = Duration.between(
                        LocalDateTime.of(2000, 1, 1, 0, 0, 0).atOffset(ZoneOffset.UTC),
                        utc).getSeconds() * 1_000_000L + utc.getNano() / 1000;
                return longToBytes(micros);
            }
            case INTERVAL: {
                PgInterval iv = (val instanceof PgInterval) ? ((PgInterval) val) : PgInterval.parse(val.toString());
                byte[] b = new byte[16];
                System.arraycopy(longToBytes(iv.getMicroseconds()), 0, b, 0, 8);
                System.arraycopy(intToBytes(iv.getDays()), 0, b, 8, 4);
                System.arraycopy(intToBytes(iv.getMonths()), 0, b, 12, 4);
                return b;
            }
            case JSONB: {
                byte[] json = PgWireValueFormatter.formatValue(val, null).getBytes(StandardCharsets.UTF_8);
                byte[] b = new byte[json.length + 1];
                b[0] = 1;
                System.arraycopy(json, 0, b, 1, json.length);
                return b;
            }
            case TEXT_ARRAY:
                return encodeBinaryArray(val, 25);
            case INT4_ARRAY:
                return encodeBinaryArray(val, 23);
            default:
                return PgWireValueFormatter.formatValue(val, null).getBytes(StandardCharsets.UTF_8);
        }
    }

    // ---- Encoding: binary numeric ----

    /** Encode a numeric/decimal value in PG binary numeric format, returning byte[]. */
    private static byte[] encodeBinaryNumericToBytes(Object val) {
        BigDecimal bd;
        if (val instanceof BigDecimal) bd = ((BigDecimal) val);
        else if (val instanceof Double && ((Double) val).isNaN()) {
            Double d = (Double) val;
            return new byte[]{0, 0, 0, 0, (byte) 0xC0, 0, 0, 0};
        }
        else bd = new BigDecimal(val.toString());

        // Materialize negative scale (numeric(p,-s)) into real trailing zeros; PG's dscale is >= 0.
        if (bd.scale() < 0) bd = bd.setScale(0);
        String unscaled = bd.unscaledValue().abs().toString();
        int scale = bd.scale();
        boolean negative = bd.signum() < 0;

        int digitsBeforeDecimal = unscaled.length() - scale;
        int padFront = ((4 - (digitsBeforeDecimal % 4)) % 4);
        String padded = Strs.repeat("0", padFront) + unscaled;
        int padEnd = (4 - (padded.length() % 4)) % 4;
        padded = padded + Strs.repeat("0", padEnd);

        int ndigits = padded.length() / 4;
        while (ndigits > 0 && padded.substring((ndigits - 1) * 4, ndigits * 4).equals("0000")) {
            ndigits--;
        }
        int weight = ndigits == 0 ? 0 : (digitsBeforeDecimal + padFront) / 4 - 1;
        int dscale = Math.max(scale, 0);

        byte[] result = new byte[8 + ndigits * 2];
        result[0] = (byte) (ndigits >> 8);
        result[1] = (byte) ndigits;
        result[2] = (byte) (weight >> 8);
        result[3] = (byte) weight;
        result[4] = (byte) (negative ? 0x40 : 0x00);
        result[5] = 0;
        result[6] = (byte) (dscale >> 8);
        result[7] = (byte) dscale;
        for (int i = 0; i < ndigits; i++) {
            int digit = Integer.parseInt(padded.substring(i * 4, i * 4 + 4));
            result[8 + i * 2] = (byte) (digit >> 8);
            result[8 + i * 2 + 1] = (byte) digit;
        }
        return result;
    }

    /** Encode a BigDecimal in PG binary numeric format, writing to a ByteBuf with length prefix. */
    static void encodeBinaryNumericToBuf(ByteBuf buf, BigDecimal bd) {
        // A negative scale (e.g. numeric(10,-2) holds 1234500 as unscaled 12345 × 10^2) must be
        // materialized into real trailing zeros before encoding: PG stores the full value with a
        // dscale of 0, never a negative dscale. setScale(0) is exact here (it only adds zeros).
        if (bd.scale() < 0) bd = bd.setScale(0);
        if (bd.signum() == 0) {
            buf.writeInt(8);
            buf.writeShort(0);                    // ndigits
            buf.writeShort(0);                    // weight
            buf.writeShort(0x0000);               // sign: positive
            buf.writeShort(Math.max(bd.scale(), 0)); // dscale (clamp negative)
            return;
        }

        int sign = bd.signum() < 0 ? 0x4000 : 0x0000;
        bd = bd.abs();
        int dscale = Math.max(bd.scale(), 0); // clamp negative dscale

        String unscaled = bd.unscaledValue().toString();
        int intDigitCount = unscaled.length() - dscale;

        int intPad = ((4 - (intDigitCount % 4)) % 4);
        int fracDigitCount = dscale;
        int fracPad = ((4 - (fracDigitCount % 4)) % 4);

        String padded = Strs.repeat("0", intPad) + unscaled + Strs.repeat("0", fracPad);

        int totalGroups = padded.length() / 4;
        int intGroups = (intDigitCount + intPad) / 4;

        short[] digits = new short[totalGroups];
        for (int i = 0; i < totalGroups; i++) {
            digits[i] = Short.parseShort(padded.substring(i * 4, i * 4 + 4));
        }

        int firstNonZero = 0;
        while (firstNonZero < intGroups && digits[firstNonZero] == 0) firstNonZero++;

        int lastNonZero = totalGroups - 1;
        while (lastNonZero >= intGroups && digits[lastNonZero] == 0) lastNonZero--;

        int ndigits = lastNonZero - firstNonZero + 1;
        if (ndigits < 0) ndigits = 0;

        int weight = intGroups - 1 - firstNonZero;

        int payloadSize = 8 + ndigits * 2;
        buf.writeInt(payloadSize);
        buf.writeShort(ndigits);
        buf.writeShort(weight);
        buf.writeShort(sign);
        buf.writeShort(dscale);
        for (int i = firstNonZero; i <= lastNonZero && i < totalGroups; i++) {
            buf.writeShort(digits[i]);
        }
    }

    // ---- Encoding: binary arrays ----

    /**
     * Encode a one-dimensional PG array in binary format, encoding each element in the binary
     * representation for {@code elementType}. Elements come straight from the engine's
     * {@code List<Object>} representation when available (preserving typed values such as
     * {@code LocalDateTime}/{@code UUID}/{@code BigDecimal}); otherwise the array's text form is
     * parsed back into element strings, which {@link #encodeBinaryValue} then re-parses per type.
     */
    static byte[] encodeBinaryArrayTyped(Object val, int elementOid, DataType elementType) {
        List<Object> elements = extractArrayElements(val);
        boolean hasNull = false;
        for (Object e : elements) if (e == null) { hasNull = true; break; }

        ByteArrayOutputStream bufOs = new ByteArrayOutputStream();
        // ndim: PG uses 0 for an empty array, 1 otherwise (multi-dim not emitted here).
        writeInt32(bufOs, elements.isEmpty() ? 0 : 1);
        writeInt32(bufOs, hasNull ? 1 : 0);
        writeInt32(bufOs, elementOid);
        if (!elements.isEmpty()) {
            writeInt32(bufOs, elements.size());
            writeInt32(bufOs, 1); // lower bound
            for (Object e : elements) {
                if (e == null) {
                    writeInt32(bufOs, -1);
                } else {
                    byte[] encoded = encodeBinaryValue(e, elementType);
                    writeInt32(bufOs, encoded.length);
                    try { bufOs.write(encoded); } catch (IOException ex) { throw new RuntimeException(ex); }
                }
            }
        }
        return bufOs.toByteArray();
    }

    /**
     * Normalize an array value into a flat {@code List<Object>} of elements (nulls preserved).
     * Accepts the engine's native {@code List} form directly, or parses a PG array-literal string.
     */
    private static List<Object> extractArrayElements(Object val) {
        if (val instanceof List<?>) {
            return new ArrayList<>((List<?>) val);
        }
        List<Object> elements = new ArrayList<>();
        String text = PgWireValueFormatter.formatValue(val, null);
        if (text.length() > 2 && text.startsWith("{") && text.endsWith("}")) {
            String inner = text.substring(1, text.length() - 1);
            StringBuilder current = new StringBuilder();
            boolean inQuotes = false;
            boolean quotedElem = false;
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (inQuotes) {
                    if (c == '\\' && i + 1 < inner.length()) {
                        current.append(inner.charAt(++i));
                    } else if (c == '"' && i + 1 < inner.length() && inner.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else if (c == '"') {
                        inQuotes = false;
                    } else {
                        current.append(c);
                    }
                } else if (c == '"') {
                    inQuotes = true;
                    quotedElem = true;
                } else if (c == ',') {
                    addParsedElement(elements, current.toString(), quotedElem);
                    current.setLength(0);
                    quotedElem = false;
                } else {
                    current.append(c);
                }
            }
            addParsedElement(elements, current.toString(), quotedElem);
        }
        return elements;
    }

    private static void addParsedElement(List<Object> elements, String elem, boolean quoted) {
        if (!quoted && elem.equalsIgnoreCase("NULL")) {
            elements.add(null);
        } else {
            elements.add(elem);
        }
    }

    /** Encode a PG array value in binary format. */
    static byte[] encodeBinaryArray(Object val, int elementOid) {
        String text = PgWireValueFormatter.formatValue(val, null);
        List<String> elements = new ArrayList<>();
        boolean hasNull = false;
        if (text.length() > 2) {
            String inner = text.substring(1, text.length() - 1);
            StringBuilder current = new StringBuilder();
            boolean inQuotes = false;
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (inQuotes) {
                    if (c == '\\' && i + 1 < inner.length()) {
                        // Backslash escape: emit the next char literally
                        current.append(inner.charAt(++i));
                    } else if (c == '"' && i + 1 < inner.length() && inner.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else if (c == '"') {
                        inQuotes = false;
                    } else {
                        current.append(c);
                    }
                } else if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    String elem = current.toString();
                    if (elem.equalsIgnoreCase("NULL")) {
                        elements.add(null);
                        hasNull = true;
                    } else {
                        elements.add(elem);
                    }
                    current.setLength(0);
                } else {
                    current.append(c);
                }
            }
            String elem = current.toString();
            if (elem.equalsIgnoreCase("NULL")) {
                elements.add(null);
                hasNull = true;
            } else {
                elements.add(elem);
            }
        }

        ByteArrayOutputStream bufOs = new ByteArrayOutputStream();
        writeInt32(bufOs, elements.isEmpty() ? 0 : 1);
        writeInt32(bufOs, hasNull ? 1 : 0);
        writeInt32(bufOs, elementOid);
        if (!elements.isEmpty()) {
            writeInt32(bufOs, elements.size());
            writeInt32(bufOs, 1); // lower bound
            for (String e : elements) {
                if (e == null) {
                    writeInt32(bufOs, -1);
                } else {
                    byte[] encoded;
                    if (elementOid == 23) {
                        encoded = intToBytes(Integer.parseInt(e));
                    } else {
                        encoded = e.getBytes(StandardCharsets.UTF_8);
                    }
                    writeInt32(bufOs, encoded.length);
                    try { bufOs.write(encoded); } catch (IOException ex) { throw new RuntimeException(ex); }
                }
            }
        }
        return bufOs.toByteArray();
    }

    // ---- Primitive byte helpers ----

    static int readInt2(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
    }

    static int readInt4(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24) | ((bytes[offset + 1] & 0xFF) << 16)
                | ((bytes[offset + 2] & 0xFF) << 8) | (bytes[offset + 3] & 0xFF);
    }

    static long readInt8(byte[] bytes, int offset) {
        long val = 0;
        for (int i = 0; i < 8; i++) val = (val << 8) | (bytes[offset + i] & 0xFF);
        return val;
    }

    static void writeInt16(ByteArrayOutputStream baos, int v) {
        baos.write((v >> 8) & 0xFF);
        baos.write(v & 0xFF);
    }

    static void writeInt32(ByteArrayOutputStream baos, int v) {
        baos.write((v >> 24) & 0xFF);
        baos.write((v >> 16) & 0xFF);
        baos.write((v >> 8) & 0xFF);
        baos.write(v & 0xFF);
    }

    static byte[] intToBytes(int v) {
        return new byte[]{(byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }

    static byte[] longToBytes(long v) {
        return new byte[]{
            (byte) (v >> 56), (byte) (v >> 48), (byte) (v >> 40), (byte) (v >> 32),
            (byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v
        };
    }
}
