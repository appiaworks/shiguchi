package dev.appiaworks.shiguchi.gateway;

import dev.appiaworks.shiguchi.cache.store.ValueCodec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

/**
 * A {@link RenderedResponse} as bytes, for the {@code SPRING} provider of {@code rest.response-cache}:
 * content type, headers, body, the resource's entity tag, the body's strong tag and, for a body
 * {@code rest.compression} would gzip, the gzipped body, so a hit on another instance hashes and
 * compresses nothing.
 */
final class RenderedResponseCodec implements ValueCodec<RenderedResponse> {

    /** Stores the gzipped body only when the answer already computed it. */
    static final RenderedResponseCodec INSTANCE = new RenderedResponseCodec(r -> false);

    private final Predicate<RenderedResponse> compressible;

    /** {@code compressible}: whether an answer is sent gzipped, so its gzipped body is worth storing. */
    RenderedResponseCodec(Predicate<RenderedResponse> compressible) {
        this.compressible = compressible;
    }

    /** Version 2 added the strong tag and the gzipped body. */
    @Override
    public int version() {
        return 2;
    }

    @Override
    public byte[] encode(RenderedResponse value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(value.body().length + 256);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            writeNullable(
                    out,
                    value.contentType() == null ? null : value.contentType().toString());
            List<Map.Entry<String, List<String>>> headers = new ArrayList<>();
            value.headers().forEach((name, values) -> headers.add(Map.entry(name, values)));
            out.writeInt(headers.size());
            for (Map.Entry<String, List<String>> header : headers) {
                out.writeUTF(header.getKey());
                out.writeInt(header.getValue().size());
                for (String v : header.getValue()) out.writeUTF(v);
            }
            out.writeInt(value.body().length);
            out.write(value.body());
            writeNullable(out, value.resourceEtag());
            out.writeUTF(value.hashTag());
            byte[] gzipped = value.gzippedIfComputed();
            if (gzipped == null && compressible.test(value)) gzipped = value.gzipped();
            out.writeInt(gzipped == null ? -1 : gzipped.length);
            if (gzipped != null) out.write(gzipped);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    @Override
    public RenderedResponse decode(byte[] bytes) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            String contentType = readNullable(in);
            HttpHeaders headers = new HttpHeaders();
            int count = in.readInt();
            for (int i = 0; i < count; i++) {
                String name = in.readUTF();
                int values = in.readInt();
                for (int j = 0; j < values; j++) headers.add(name, in.readUTF());
            }
            byte[] body = new byte[in.readInt()];
            in.readFully(body);
            String resourceEtag = readNullable(in);
            String hashTag = in.readUTF();
            int gzippedLength = in.readInt();
            byte[] gzipped = null;
            if (gzippedLength >= 0) {
                gzipped = new byte[gzippedLength];
                in.readFully(gzipped);
            }
            return new RenderedResponse(
                    contentType == null ? null : MediaType.parseMediaType(contentType),
                    headers,
                    body,
                    resourceEtag,
                    hashTag,
                    gzipped);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeNullable(DataOutputStream out, String value) throws IOException {
        out.writeBoolean(value != null);
        if (value != null) out.writeUTF(value);
    }

    private static String readNullable(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }
}
