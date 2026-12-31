package id.senja.remotestb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Minimal protobuf wire-format writer/reader (varint + length-delimited only). */
final class Proto {
    private Proto() {}

    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Writer varintField(int field, long value) {
            writeVarint(((long) field << 3));
            writeVarint(value);
            return this;
        }

        Writer bytesField(int field, byte[] data) {
            writeVarint(((long) field << 3) | 2);
            writeVarint(data.length);
            out.write(data, 0, data.length);
            return this;
        }

        Writer stringField(int field, String s) {
            return bytesField(field, s.getBytes(StandardCharsets.UTF_8));
        }

        Writer messageField(int field, Writer sub) {
            return bytesField(field, sub.toByteArray());
        }

        private void writeVarint(long v) {
            while (true) {
                int b = (int) (v & 0x7f);
                v >>>= 7;
                if (v == 0) {
                    out.write(b);
                    return;
                }
                out.write(b | 0x80);
            }
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    static final class Field {
        final int number;
        final long varint;      // valid when bytes == null
        final byte[] bytes;     // non-null for length-delimited

        Field(int number, long varint, byte[] bytes) {
            this.number = number;
            this.varint = varint;
            this.bytes = bytes;
        }

        List<Field> subFields() {
            return bytes == null ? new ArrayList<Field>() : parse(bytes);
        }

        String string() {
            return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
        }
    }

    static List<Field> parse(byte[] data) {
        List<Field> fields = new ArrayList<>();
        int[] pos = {0};
        while (pos[0] < data.length) {
            long tag = readVarint(data, pos);
            int number = (int) (tag >>> 3);
            int wire = (int) (tag & 7);
            if (number <= 0) break;
            switch (wire) {
                case 0:
                    fields.add(new Field(number, readVarint(data, pos), null));
                    break;
                case 2: {
                    long len = readVarint(data, pos);
                    if (len < 0 || pos[0] + len > data.length) return fields;
                    byte[] b = new byte[(int) len];
                    System.arraycopy(data, pos[0], b, 0, (int) len);
                    pos[0] += (int) len;
                    fields.add(new Field(number, 0, b));
                    break;
                }
                case 1:
                    pos[0] += 8;
                    break;
                case 5:
                    pos[0] += 4;
                    break;
                default:
                    return fields;
            }
        }
        return fields;
    }

    private static long readVarint(byte[] data, int[] pos) {
        long result = 0;
        int shift = 0;
        while (pos[0] < data.length && shift < 64) {
            int b = data[pos[0]++] & 0xff;
            result |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
        }
        return result;
    }

    static Field first(List<Field> fields, int number) {
        for (Field f : fields) if (f.number == number) return f;
        return null;
    }

    static long varintOf(List<Field> fields, int number, long def) {
        Field f = first(fields, number);
        return f == null ? def : f.varint;
    }

    /** Write one varint-length-prefixed message. */
    static void writeMessage(OutputStream out, byte[] msg) throws IOException {
        long len = msg.length;
        while (true) {
            int b = (int) (len & 0x7f);
            len >>>= 7;
            if (len == 0) {
                out.write(b);
                break;
            }
            out.write(b | 0x80);
        }
        out.write(msg);
        out.flush();
    }

    /** Read one varint-length-prefixed message; null on clean EOF. */
    static byte[] readMessage(InputStream in) throws IOException {
        long len = 0;
        int shift = 0;
        while (true) {
            int b = in.read();
            if (b < 0) return null;
            len |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
            if (shift > 35) throw new IOException("varint terlalu panjang");
        }
        if (len < 0 || len > 4 * 1024 * 1024) throw new IOException("pesan terlalu besar: " + len);
        byte[] msg = new byte[(int) len];
        int read = 0;
        while (read < msg.length) {
            int n = in.read(msg, read, msg.length - read);
            if (n < 0) return null;
            read += n;
        }
        return msg;
    }
}
