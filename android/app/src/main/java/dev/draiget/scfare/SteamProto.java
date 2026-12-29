package dev.draiget.scfare;

import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Lightweight zero-dependency Protocol Buffers wire codec, Valve KeyValues (VDF) parser,
 * and Steam JWT helpers used by the built-in SteamPipe downloader.
 */
final class SteamProto {
    static final int WIRE_VARINT = 0;
    static final int WIRE_FIXED64 = 1;
    static final int WIRE_BYTES = 2;
    static final int WIRE_FIXED32 = 5;

    private SteamProto() {}

    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private void writeRawVarint(long v) {
            while (true) {
                if ((v & ~0x7FL) == 0L) {
                    out.write((int) v);
                    return;
                }
                out.write((int) ((v & 0x7FL) | 0x80L));
                v >>>= 7;
            }
        }

        private void writeTag(int field, int wireType) {
            writeRawVarint(((long) field << 3) | wireType);
        }

        Writer varint(int field, long value) {
            writeTag(field, WIRE_VARINT);
            writeRawVarint(value);
            return this;
        }

        Writer bool(int field, boolean value) {
            return varint(field, value ? 1L : 0L);
        }

        Writer fixed32(int field, int value) {
            writeTag(field, WIRE_FIXED32);
            out.write(value & 0xFF);
            out.write((value >>> 8) & 0xFF);
            out.write((value >>> 16) & 0xFF);
            out.write((value >>> 24) & 0xFF);
            return this;
        }

        Writer fixed64(int field, long value) {
            writeTag(field, WIRE_FIXED64);
            for (int i = 0; i < 8; i++) {
                out.write((int) ((value >>> (8 * i)) & 0xFFL));
            }
            return this;
        }

        Writer bytes(int field, byte[] data) {
            if (data == null) return this;
            writeTag(field, WIRE_BYTES);
            writeRawVarint(data.length);
            out.write(data, 0, data.length);
            return this;
        }

        Writer string(int field, String value) {
            if (value == null) return this;
            return bytes(field, value.getBytes(StandardCharsets.UTF_8));
        }

        Writer message(int field, Writer nested) {
            return bytes(field, nested.toByteArray());
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    static final class Reader {
        private final byte[] buf;
        private int pos;
        private final int limit;
        int field;
        int wireType;

        Reader(byte[] data) {
            this(data, 0, data != null ? data.length : 0);
        }

        Reader(byte[] data, int off, int len) {
            this.buf = data != null ? data : new byte[0];
            this.pos = off;
            this.limit = Math.min(this.buf.length, off + len);
        }

        boolean next() throws IOException {
            if (pos >= limit) {
                return false;
            }
            long tag = readRawVarint();
            field = (int) (tag >>> 3);
            wireType = (int) (tag & 7L);
            if (field <= 0) {
                throw new IOException("Invalid protobuf field tag: " + tag);
            }
            return true;
        }

        long readRawVarint() throws IOException {
            long result = 0L;
            int shift = 0;
            while (shift < 64) {
                if (pos >= limit) {
                    throw new IOException("Truncated protobuf varint");
                }
                int b = buf[pos++] & 0xFF;
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return result;
                }
                shift += 7;
            }
            throw new IOException("Malformed protobuf varint");
        }

        int readInt32() throws IOException {
            return (int) readRawVarint();
        }

        long readInt64() throws IOException {
            return readRawVarint();
        }

        boolean readBool() throws IOException {
            return readRawVarint() != 0L;
        }

        int readFixed32() throws IOException {
            if (pos + 4 > limit) {
                throw new IOException("Truncated protobuf fixed32");
            }
            int v = (buf[pos] & 0xFF)
                | ((buf[pos + 1] & 0xFF) << 8)
                | ((buf[pos + 2] & 0xFF) << 16)
                | ((buf[pos + 3] & 0xFF) << 24);
            pos += 4;
            return v;
        }

        long readFixed64() throws IOException {
            if (pos + 8 > limit) {
                throw new IOException("Truncated protobuf fixed64");
            }
            long v = 0L;
            for (int i = 0; i < 8; i++) {
                v |= ((long) (buf[pos + i] & 0xFF)) << (8 * i);
            }
            pos += 8;
            return v;
        }

        float readFloat() throws IOException {
            return Float.intBitsToFloat(readFixed32());
        }

        byte[] readBytes() throws IOException {
            int len = (int) readRawVarint();
            if (len < 0 || pos + len > limit) {
                throw new IOException("Truncated protobuf bytes (len=" + len + ")");
            }
            byte[] out = new byte[len];
            System.arraycopy(buf, pos, out, 0, len);
            pos += len;
            return out;
        }

        String readString() throws IOException {
            return new String(readBytes(), StandardCharsets.UTF_8);
        }

        Reader readSubMessage() throws IOException {
            int len = (int) readRawVarint();
            if (len < 0 || pos + len > limit) {
                throw new IOException("Truncated protobuf submessage (len=" + len + ")");
            }
            Reader sub = new Reader(buf, pos, len);
            pos += len;
            return sub;
        }

        void skip() throws IOException {
            switch (wireType) {
                case WIRE_VARINT:
                    readRawVarint();
                    break;
                case WIRE_FIXED64:
                    if (pos + 8 > limit) throw new IOException("Truncated fixed64");
                    pos += 8;
                    break;
                case WIRE_BYTES:
                    int len = (int) readRawVarint();
                    if (len < 0 || pos + len > limit) throw new IOException("Truncated bytes");
                    pos += len;
                    break;
                case WIRE_FIXED32:
                    if (pos + 4 > limit) throw new IOException("Truncated fixed32");
                    pos += 4;
                    break;
                default:
                    throw new IOException("Unsupported protobuf wire type: " + wireType);
            }
        }
    }

    /** Extracts SteamID64 from the `sub` claim of a Steam JWT refresh/access token, or 0 if unavailable. */
    static long parseJwtSteamId(String jwt) {
        if (jwt == null) return 0L;
        String[] parts = jwt.split("\\.");
        if (parts.length < 2) return 0L;
        try {
            byte[] payload = Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            JSONObject obj = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            String sub = obj.optString("sub", "");
            if (!sub.isEmpty()) {
                return Long.parseLong(sub);
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    static String toHex(byte[] bytes) {
        if (bytes == null) return "";
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xFF;
            out[i * 2] = hex[b >>> 4];
            out[i * 2 + 1] = hex[b & 0x0F];
        }
        return new String(out);
    }

    static byte[] fromHex(String hex) {
        if (hex == null) return new byte[0];
        String s = hex.trim();
        if ((s.length() & 1) != 0) {
            s = "0" + s;
        }
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Valve KeyValues (text VDF) parser for PICS appinfo buffer
    // -------------------------------------------------------------------------

    static final class VdfNode {
        final String name;
        String value;
        final Map<String, VdfNode> children = new LinkedHashMap<>();

        VdfNode(String name) {
            this.name = name;
        }

        VdfNode get(String key) {
            return children.get(key.toLowerCase(Locale.ROOT));
        }

        String str(String key) {
            VdfNode n = get(key);
            return n != null && n.value != null ? n.value : "";
        }

        List<VdfNode> list() {
            return new ArrayList<>(children.values());
        }
    }

    static VdfNode parseVdf(String text) {
        VdfParser p = new VdfParser(text != null ? text : "");
        return p.parseRoot();
    }

    private static final class VdfParser {
        private final String s;
        private int pos;

        VdfParser(String s) {
            this.s = s;
        }

        VdfNode parseRoot() {
            VdfNode root = new VdfNode("");
            parseObject(root);
            return root;
        }

        private void parseObject(VdfNode parent) {
            while (true) {
                skipWs();
                if (pos >= s.length()) return;
                char c = s.charAt(pos);
                if (c == '}') {
                    pos++;
                    return;
                }
                String key = readToken();
                if (key == null) return;
                skipWs();
                if (pos >= s.length()) return;
                if (s.charAt(pos) == '{') {
                    pos++;
                    VdfNode child = new VdfNode(key);
                    parseObject(child);
                    parent.children.put(key.toLowerCase(Locale.ROOT), child);
                } else {
                    String val = readToken();
                    VdfNode child = new VdfNode(key);
                    child.value = val != null ? val : "";
                    parent.children.put(key.toLowerCase(Locale.ROOT), child);
                }
            }
        }

        private void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\0') {
                    pos++;
                } else if (c == '/' && pos + 1 < s.length() && s.charAt(pos + 1) == '/') {
                    pos += 2;
                    while (pos < s.length() && s.charAt(pos) != '\n') pos++;
                } else {
                    break;
                }
            }
        }

        private String readToken() {
            skipWs();
            if (pos >= s.length()) return null;
            char c = s.charAt(pos);
            if (c == '{' || c == '}') return null;
            StringBuilder sb = new StringBuilder();
            if (c == '"') {
                pos++;
                while (pos < s.length()) {
                    char ch = s.charAt(pos++);
                    if (ch == '"') break;
                    if (ch == '\\' && pos < s.length()) {
                        char esc = s.charAt(pos++);
                        if (esc == 'n') sb.append('\n');
                        else if (esc == 't') sb.append('\t');
                        else sb.append(esc);
                    } else {
                        sb.append(ch);
                    }
                }
            } else {
                while (pos < s.length()) {
                    char ch = s.charAt(pos);
                    if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '{' || ch == '}' || ch == '"') {
                        break;
                    }
                    sb.append(ch);
                    pos++;
                }
            }
            return sb.toString();
        }
    }
}
