package dev.appiaworks.shiguchi.rest;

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

    private final boolean formulaGuard;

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
        return ProtoCsv.of(responseType, options(options)).write(response);
    }

    @Override
    public StreamEncoder streamEncoder(Descriptor itemType, Map<String, String> options) {
        // Each streamed message is one row source; `rows` names a field of a unary response only.
        ProtoCsv csv = ProtoCsv.ofRow(itemType, options(options));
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
