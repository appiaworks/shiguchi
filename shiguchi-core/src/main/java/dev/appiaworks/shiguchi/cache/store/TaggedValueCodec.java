package dev.appiaworks.shiguchi.cache.store;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Encodes the plain values of a JSON-like tree, each with a type tag, so a {@code Long} comes back a
 * {@code Long} and a {@code byte[]} a {@code byte[]}, whatever serializer the cache uses: maps
 * (as {@link LinkedHashMap}, order kept, string keys), lists, {@code String}, {@code Long},
 * {@code Integer}, {@code Short}, {@code Byte}, {@code Double}, {@code Float}, {@code BigInteger},
 * {@code BigDecimal}, {@code Boolean}, {@code byte[]} and null. Any other type fails {@link #encode}.
 */
public final class TaggedValueCodec implements ValueCodec<Object> {

    /** The shared instance; the codec has no state. */
    public static final TaggedValueCodec INSTANCE = new TaggedValueCodec();

    private static final int NULL = 0;
    private static final int MAP = 1;
    private static final int LIST = 2;
    private static final int STRING = 3;
    private static final int LONG = 4;
    private static final int INT = 5;
    private static final int SHORT = 6;
    private static final int BYTE = 7;
    private static final int DOUBLE = 8;
    private static final int FLOAT = 9;
    private static final int BIG_INTEGER = 10;
    private static final int BIG_DECIMAL = 11;
    private static final int TRUE = 12;
    private static final int FALSE = 13;
    private static final int BYTES = 14;

    @Override
    public byte[] encode(Object value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            write(out, value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    @Override
    public Object decode(byte[] bytes) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            return read(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(DataOutputStream out, Object value) throws IOException {
        switch (value) {
            case null -> out.writeByte(NULL);
            case Map<?, ?> map -> {
                out.writeByte(MAP);
                out.writeInt(map.size());
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (!(e.getKey() instanceof String key)) {
                        throw new IllegalArgumentException("cannot cache a map key of type "
                                + (e.getKey() == null
                                        ? "null"
                                        : e.getKey().getClass().getName()));
                    }
                    writeString(out, key);
                    write(out, e.getValue());
                }
            }
            case List<?> list -> {
                out.writeByte(LIST);
                out.writeInt(list.size());
                for (Object item : list) write(out, item);
            }
            case String s -> {
                out.writeByte(STRING);
                writeString(out, s);
            }
            case Long l -> {
                out.writeByte(LONG);
                out.writeLong(l);
            }
            case Integer i -> {
                out.writeByte(INT);
                out.writeInt(i);
            }
            case Short s -> {
                out.writeByte(SHORT);
                out.writeShort(s);
            }
            case Byte b -> {
                out.writeByte(BYTE);
                out.writeByte(b);
            }
            case Double d -> {
                out.writeByte(DOUBLE);
                out.writeDouble(d);
            }
            case Float f -> {
                out.writeByte(FLOAT);
                out.writeFloat(f);
            }
            case BigInteger b -> {
                out.writeByte(BIG_INTEGER);
                writeBytes(out, b.toByteArray());
            }
            case BigDecimal d -> {
                out.writeByte(BIG_DECIMAL);
                writeString(out, d.toString());
            }
            case Boolean b -> out.writeByte(b ? TRUE : FALSE);
            case byte[] b -> {
                out.writeByte(BYTES);
                writeBytes(out, b);
            }
            default ->
                throw new IllegalArgumentException(
                        "cannot cache a value of type " + value.getClass().getName());
        }
    }

    private static Object read(DataInputStream in) throws IOException {
        int tag = in.readUnsignedByte();
        return switch (tag) {
            case NULL -> null;
            case MAP -> {
                int size = in.readInt();
                Map<String, Object> map = LinkedHashMap.newLinkedHashMap(size);
                for (int i = 0; i < size; i++) map.put(readString(in), read(in));
                yield map;
            }
            case LIST -> {
                int size = in.readInt();
                List<Object> list = new ArrayList<>(size);
                for (int i = 0; i < size; i++) list.add(read(in));
                yield list;
            }
            case STRING -> readString(in);
            case LONG -> in.readLong();
            case INT -> in.readInt();
            case SHORT -> in.readShort();
            case BYTE -> in.readByte();
            case DOUBLE -> in.readDouble();
            case FLOAT -> in.readFloat();
            case BIG_INTEGER -> new BigInteger(readBytes(in));
            case BIG_DECIMAL -> new BigDecimal(readString(in));
            case TRUE -> Boolean.TRUE;
            case FALSE -> Boolean.FALSE;
            case BYTES -> readBytes(in);
            default -> throw new IOException("unknown value tag " + tag);
        };
    }

    // writeUTF caps at 64 KB: strings go as length-prefixed UTF-8 instead
    private static void writeString(DataOutputStream out, String s) throws IOException {
        writeBytes(out, s.getBytes(StandardCharsets.UTF_8));
    }

    private static String readString(DataInputStream in) throws IOException {
        return new String(readBytes(in), StandardCharsets.UTF_8);
    }

    private static void writeBytes(DataOutputStream out, byte[] b) throws IOException {
        out.writeInt(b.length);
        out.write(b);
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0) throw new IOException("negative length " + length);
        byte[] b = in.readNBytes(length);
        if (b.length != length) throw new IOException("truncated payload");
        return b;
    }
}
