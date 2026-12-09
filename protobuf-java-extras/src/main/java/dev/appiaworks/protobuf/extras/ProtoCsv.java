package dev.appiaworks.protobuf.extras;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Flattens a protobuf message, already in its JSON-shaped {@code Map} form (what the gateway's
 * serializers produce, keyed by JSON name), into CSV rows. The columns come from the message
 * descriptor, so a header is known before the first row and a stream can write rows one at a time.
 *
 * <p>Layout:
 *
 * <ul>
 *   <li>scalars, enums and the scalar well-known types (Timestamp, Duration, wrappers, FieldMask)
 *       are one column each, in the ProtoJson spelling (ISO timestamps, enum names, base64 bytes);
 *   <li>a singular message is flattened into dotted columns ({@code customer.address.city});
 *   <li>a repeated scalar is one column, values joined with {@code |};
 *   <li>one repeated message field per row type expands to one row per element, the parent's
 *       columns repeated on each row; an empty list still yields the parent row, with empty cells
 *       (a left join). Further repeated message fields, maps, {@code Struct}/{@code Value}/{@code
 *       Any} and recursive messages beyond {@link #MAX_DEPTH} are left out of the default columns;
 *   <li>a list response (one repeated message field, the first field of the message) has its rows
 *       in that field; any other response is one row. Name the field with {@link Options#rows}
 *       to pick it explicitly.
 * </ul>
 *
 * <p>Output follows RFC 4180: comma separated, CRLF line ends, fields quoted when they contain a
 * comma, quote or line break. String values starting with {@code = + - @}, tab or CR get a leading
 * apostrophe so a spreadsheet does not read them as a formula; numbers, enums and timestamps are
 * never touched. Switch it off with {@link Options#formulaGuard}.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.1.0")
public final class ProtoCsv {

    /** Deepest nesting of singular messages flattened into columns. */
    public static final int MAX_DEPTH = 5;

    private static final String JOIN = "|";
    private static final byte[] CRLF = {'\r', '\n'};

    private static final Set<String> NOT_FLAT = Set.of(
            "google.protobuf.Struct",
            "google.protobuf.Value",
            "google.protobuf.ListValue",
            "google.protobuf.Any",
            "google.protobuf.Empty");

    /** Per-call choices. {@code fields} is a field mask relative to the row message. */
    public record Options(String rows, List<String> fields, boolean header, boolean formulaGuard) {
        public static final Options DEFAULT = new Options(null, List.of(), true, true);

        public Options {
            fields = fields == null ? List.of() : List.copyOf(fields);
        }

        public Options withRows(String rows) {
            return new Options(rows, fields, header, formulaGuard);
        }

        public Options withFields(List<String> fields) {
            return new Options(rows, fields, header, formulaGuard);
        }

        public Options withHeader(boolean header) {
            return new Options(rows, fields, header, formulaGuard);
        }

        public Options withFormulaGuard(boolean formulaGuard) {
            return new Options(rows, fields, header, formulaGuard);
        }
    }

    private record Column(String header, String[] path, boolean text) {}

    private final String[] rowsPath;
    private final String[] expandPath;
    private final List<Column> base = new ArrayList<>();
    private final List<Column> expanded = new ArrayList<>();
    private final boolean header;
    private final boolean guard;

    private ProtoCsv(Descriptor type, Options options, boolean detectRows) {
        this.header = options.header();
        this.guard = options.formulaGuard();
        Descriptor rowType = type;
        String[] rp = new String[0];
        if (options.rows() != null && !options.rows().isBlank()) {
            FieldDescriptor f = find(type, options.rows().trim());
            if (f == null || !f.isRepeated() || f.getJavaType() != FieldDescriptor.JavaType.MESSAGE || f.isMapField()) {
                throw new IllegalArgumentException(
                        "rows=" + options.rows() + " is not a repeated message field of " + type.getFullName());
            }
            rp = new String[] {f.getJsonName()};
            rowType = f.getMessageType();
        } else if (detectRows) {
            // A list response, by the AIP-132 shape: its one repeated message field comes first.
            FieldDescriptor only = null;
            int count = 0;
            int lowest = Integer.MAX_VALUE;
            for (FieldDescriptor f : type.getFields()) {
                lowest = Math.min(lowest, f.getNumber());
                if (f.isRepeated() && !f.isMapField() && f.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
                    only = f;
                    count++;
                }
            }
            if (count == 1
                    && only.getNumber() == lowest
                    && !NOT_FLAT.contains(only.getMessageType().getFullName())) {
                rp = new String[] {only.getJsonName()};
                rowType = only.getMessageType();
            }
        }
        this.rowsPath = rp;

        List<String> paths = new ArrayList<>();
        for (String p : options.fields()) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            // A mask may be written against the whole response; the row message is what it names.
            if (rowsPath.length > 0) {
                String lead = rowsPath[0];
                FieldDescriptor rf = find(type, lead);
                if (rf != null && (t.equals(rf.getName()) || t.equals(rf.getJsonName()))) continue;
                if (rf != null && (t.startsWith(rf.getName() + ".") || t.startsWith(rf.getJsonName() + "."))) {
                    t = t.substring(t.indexOf('.') + 1);
                }
            }
            paths.add(t);
        }

        String[] expand = null;
        if (paths.isEmpty()) {
            expand = collect(rowType, new String[0], "", 0, null, false);
        } else {
            for (String p : paths) {
                Descriptor d = rowType;
                List<String> segs = new ArrayList<>();
                String prefix = "";
                String[] open = null;
                String[] parts = p.split("\\.");
                for (int i = 0; i < parts.length; i++) {
                    FieldDescriptor f = find(d, parts[i]);
                    if (f == null) {
                        throw new IllegalArgumentException(
                                "Unknown field '" + p + "' (no '" + parts[i] + "' on " + d.getFullName() + ")");
                    }
                    segs.add(f.getJsonName());
                    prefix = prefix.isEmpty() ? f.getJsonName() : prefix + "." + f.getJsonName();
                    boolean last = i == parts.length - 1;
                    if (f.getJavaType() == FieldDescriptor.JavaType.MESSAGE
                            && !f.isMapField()
                            && !isLeafMessage(f.getMessageType())) {
                        if (f.isRepeated()) {
                            if (expand != null && !String.join(".", expand).equals(String.join(".", segs))) {
                                throw new IllegalArgumentException(
                                        "'" + p + "' is a second repeated message field; only one expands to rows");
                            }
                            expand = segs.toArray(new String[0]);
                            open = expand;
                        }
                        d = f.getMessageType();
                        if (last) {
                            expand = collect(
                                    d, segs.toArray(new String[0]), prefix, 0, expand, f.isRepeated() || open != null);
                        }
                    } else if (!last) {
                        throw new IllegalArgumentException("'" + p + "': '" + parts[i] + "' has no sub-fields");
                    } else {
                        Column c = new Column(prefix, segs.toArray(new String[0]), isText(f));
                        if (open != null) expanded.add(c);
                        else base.add(c);
                    }
                }
            }
        }
        this.expandPath = expand;
        if (expand != null) {
            // Columns under the expanded field read relative to each element.
            List<Column> rel = new ArrayList<>();
            for (Column c : expanded) {
                String[] sub = new String[c.path.length - expand.length];
                System.arraycopy(c.path, expand.length, sub, 0, sub.length);
                rel.add(new Column(c.header, sub, c.text));
            }
            expanded.clear();
            expanded.addAll(rel);
        }
        if (base.isEmpty() && expanded.isEmpty()) {
            throw new IllegalArgumentException(type.getFullName() + " has no fields that map to CSV columns");
        }
    }

    /** Walks {@code d}, adding columns; returns the expansion path in force (possibly newly found). */
    private String[] collect(Descriptor d, String[] at, String prefix, int depth, String[] expand, boolean inExpand) {
        for (FieldDescriptor f : d.getFields()) {
            String name = prefix.isEmpty() ? f.getJsonName() : prefix + "." + f.getJsonName();
            String[] path = append(at, f.getJsonName());
            if (f.isMapField()) continue;
            if (f.getJavaType() != FieldDescriptor.JavaType.MESSAGE || isLeafMessage(f.getMessageType())) {
                if (NOT_FLAT.contains(
                        f.getJavaType() == FieldDescriptor.JavaType.MESSAGE
                                ? f.getMessageType().getFullName()
                                : "")) continue;
                Column c = new Column(name, path, isText(f));
                if (inExpand) expanded.add(c);
                else base.add(c);
                continue;
            }
            if (NOT_FLAT.contains(f.getMessageType().getFullName()) || depth >= MAX_DEPTH) continue;
            if (f.isRepeated()) {
                if (expand != null || inExpand) continue; // only one expansion per row
                expand = path;
                expand = collect(f.getMessageType(), path, name, depth + 1, expand, true);
            } else {
                expand = collect(f.getMessageType(), path, name, depth + 1, expand, inExpand);
            }
        }
        return expand;
    }

    private static String[] append(String[] a, String s) {
        String[] r = java.util.Arrays.copyOf(a, a.length + 1);
        r[a.length] = s;
        return r;
    }

    private static FieldDescriptor find(Descriptor d, String name) {
        FieldDescriptor f = d.findFieldByName(name);
        if (f != null) return f;
        for (FieldDescriptor c : d.getFields()) if (c.getJsonName().equals(name)) return c;
        return null;
    }

    /** Messages written as one scalar cell: the well-known types that serialize to a JSON scalar. */
    private static boolean isLeafMessage(Descriptor m) {
        String n = m.getFullName();
        return n.equals("google.protobuf.Timestamp")
                || n.equals("google.protobuf.Duration")
                || n.equals("google.protobuf.FieldMask")
                || (n.startsWith("google.protobuf.")
                        && n.endsWith("Value")
                        && !n.equals("google.protobuf.Value")
                        && !n.equals("google.protobuf.ListValue"));
    }

    private static boolean isText(FieldDescriptor f) {
        return f.getJavaType() == FieldDescriptor.JavaType.STRING;
    }

    /** Columns and layout for {@code type} (a response, or one streamed item). */
    public static ProtoCsv of(Descriptor type, Options options) {
        return new ProtoCsv(type, options == null ? Options.DEFAULT : options, true);
    }

    /** Like {@link #of} for a message that is itself the row (a streamed item); no list field is looked for. */
    public static ProtoCsv ofRow(Descriptor type, Options options) {
        return new ProtoCsv(type, (options == null ? Options.DEFAULT : options).withRows(null), false);
    }

    /** The header names, in column order. */
    public List<String> columns() {
        List<String> out = new ArrayList<>();
        for (Column c : base) out.add(c.header);
        for (Column c : expanded) out.add(c.header);
        return out;
    }

    /** The header line, or no bytes when the options switched it off. */
    public byte[] header() {
        if (!header) return new byte[0];
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String h : columns()) {
            if (!first) sb.append(',');
            first = false;
            quote(sb, h);
        }
        return line(sb);
    }

    /** All rows of one serialized response (or, with {@code rows}, of its list field). */
    public byte[] rows(Map<String, Object> response) {
        StringBuilder sb = new StringBuilder();
        if (rowsPath.length > 0) {
            Object list = response.get(rowsPath[0]);
            if (list instanceof List<?> l) {
                for (Object item : l) {
                    if (item instanceof Map<?, ?> m) row(sb, cast(m));
                }
            }
        } else {
            row(sb, response);
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** A whole response: header, then its rows. */
    public byte[] write(Map<String, Object> response) {
        byte[] h = header();
        byte[] r = rows(response);
        byte[] out = new byte[h.length + r.length];
        System.arraycopy(h, 0, out, 0, h.length);
        System.arraycopy(r, 0, out, h.length, r.length);
        return out;
    }

    private void row(StringBuilder sb, Map<String, Object> item) {
        List<String> lead = new ArrayList<>(base.size());
        for (Column c : base) lead.add(cell(c, item));
        Object list = expandPath == null ? null : walk(item, expandPath);
        if (expandPath == null || !(list instanceof List<?> l) || l.isEmpty()) {
            if (expandPath != null) {
                for (int i = 0; i < expanded.size(); i++) lead.add("");
            }
            emit(sb, lead);
            return;
        }
        for (Object element : l) {
            List<String> cells = new ArrayList<>(lead);
            Map<String, Object> m = element instanceof Map<?, ?> mm ? cast(mm) : Map.of();
            for (Column c : expanded) cells.add(cell(c, m));
            emit(sb, cells);
        }
    }

    private void emit(StringBuilder sb, List<String> cells) {
        boolean first = true;
        for (String c : cells) {
            if (!first) sb.append(',');
            first = false;
            quote(sb, c);
        }
        sb.append("\r\n");
    }

    private String cell(Column c, Map<String, Object> from) {
        Object v = walk(from, c.path);
        if (v == null) return "";
        if (v instanceof List<?> l) {
            StringBuilder sb = new StringBuilder();
            for (Object o : l) {
                if (sb.length() > 0) sb.append(JOIN);
                sb.append(text(c, o));
            }
            return sb.toString();
        }
        return text(c, v);
    }

    private String text(Column c, Object v) {
        String s = String.valueOf(v);
        if (guard && c.text && !s.isEmpty()) {
            char ch = s.charAt(0);
            if (ch == '=' || ch == '+' || ch == '-' || ch == '@' || ch == '\t' || ch == '\r') return "'" + s;
        }
        return s;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    private static Object walk(Map<String, Object> from, String[] path) {
        Object cur = from;
        for (String p : path) {
            if (!(cur instanceof Map<?, ?> m)) return null;
            cur = m.get(p);
        }
        return cur;
    }

    private static void quote(StringBuilder sb, String s) {
        boolean need = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == ',' || ch == '"' || ch == '\r' || ch == '\n') {
                need = true;
                break;
            }
        }
        if (!need) {
            sb.append(s);
            return;
        }
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '"') sb.append('"');
            sb.append(ch);
        }
        sb.append('"');
    }

    private static byte[] line(StringBuilder sb) {
        sb.append((char) CRLF[0]).append((char) CRLF[1]);
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }
}
