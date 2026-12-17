package dev.appiaworks.shiguchi.rest;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.protobuf.Descriptors.Descriptor;
import dev.appiaworks.protobuf.extras.ProtoCsv;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * {@code Accept: text/csv} on the gateway's REST surface: the response is flattened to CSV by
 * {@link ProtoCsv}. Responses only; a {@code text/csv} request body is refused.
 *
 * <p>The caller shapes the output:
 *
 * <ul>
 *   <li>{@code ?fields=} / {@code X-Fields}, the read mask the gateway already knows, picks and
 *       orders the columns (snake_case or JSON names, dotted for nested fields);
 *   <li>{@code Accept: text/csv; rows=items} names the repeated field holding the rows when the
 *       response has more than one;
 *   <li>{@code Accept: text/csv; header=absent} drops the header line.
 * </ul>
 *
 * Server-streaming routes stream one row per message, header first.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.1.0")
@Component
@ConditionalOnProperty(prefix = "shiguchi.rest.csv", name = "enabled", havingValue = "true")
public class CsvRestBodyCodec implements RestBodyCodec {

    public static final String TEXT_CSV = "text/csv";

    /** Layouts kept per message type: {@code ?fields=} is caller input, so the number is bounded. */
    private static final int MAX_LAYOUTS_PER_TYPE = 64;

    /** A mask naming more columns than this is built per response and not kept. */
    private static final int MAX_CACHED_FIELDS = 64;

    private record Layout(boolean itemIsRow, ProtoCsv.Options options) {}

    private final boolean formulaGuard;

    // Building a layout walks the descriptor. Keys are weak, so compared by identity, and the
    // layouts of a reloaded schema go with its descriptors (a ProtoCsv holds no descriptor).
    private final Cache<Descriptor, Cache<Layout, ProtoCsv>> layouts =
            Caffeine.newBuilder().weakKeys().build();

    @Autowired
    public CsvRestBodyCodec(GatewayProperties properties) {
        this(properties == null
                || properties.getRest() == null
                || properties.getRest().getCsv() == null
                || properties.getRest().getCsv().isFormulaGuard());
    }

    public CsvRestBodyCodec(boolean formulaGuard) {
        this.formulaGuard = formulaGuard;
    }

    @Override
    public String mediaType() {
        return TEXT_CSV;
    }

    @Override
    public boolean supports(String mediaType) {
        return mediaType != null && TEXT_CSV.equals(mediaType.toLowerCase(Locale.ROOT));
    }

    @Override
    public Map<String, Object> decode(byte[] body, Descriptor requestType) {
        throw new IllegalArgumentException("text/csv is a response format; send the request as application/json");
    }

    @Override
    public byte[] encode(Map<String, Object> response, Descriptor responseType) {
        return encode(response, responseType, Map.of());
    }

    @Override
    public byte[] encode(Map<String, Object> response, Descriptor responseType, Map<String, String> options) {
        return layout(responseType, false, options(options)).write(response);
    }

    @Override
    public StreamEncoder streamEncoder(Descriptor itemType, Map<String, String> options) {
        // Each streamed message is one row source; `rows` names a field of a unary response only.
        ProtoCsv csv = layout(itemType, true, options(options));
        return new StreamEncoder() {
            @Override
            public byte[] preamble() {
                return csv.header();
            }

            @Override
            public byte[] item(Map<String, Object> item) {
                return csv.rows(item);
            }
        };
    }

    private ProtoCsv layout(Descriptor type, boolean itemIsRow, ProtoCsv.Options options) {
        if (options.fields().size() > MAX_CACHED_FIELDS) {
            return build(type, new Layout(itemIsRow, options));
        }
        // A layout that cannot be built throws here and is not kept.
        return layouts.get(
                        type,
                        t -> Caffeine.newBuilder()
                                .maximumSize(MAX_LAYOUTS_PER_TYPE)
                                .build())
                .get(new Layout(itemIsRow, options), layout -> build(type, layout));
    }

    private static ProtoCsv build(Descriptor type, Layout layout) {
        return layout.itemIsRow() ? ProtoCsv.ofRow(type, layout.options()) : ProtoCsv.of(type, layout.options());
    }

    private ProtoCsv.Options options(Map<String, String> o) {
        String header = o.get("header");
        if (header != null && !header.equals("present") && !header.equals("absent")) {
            throw new IllegalArgumentException("header must be present or absent, not '" + header + "'");
        }
        String fields = o.get("fields");
        List<String> paths = fields == null || fields.isBlank() ? List.of() : Arrays.asList(fields.split(","));
        return new ProtoCsv.Options(o.get("rows"), paths, !"absent".equals(header), formulaGuard);
    }
}
