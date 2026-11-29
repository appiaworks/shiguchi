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
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

/**
 * A {@link RenderedResponse} as bytes, for the {@code SPRING} provider of {@code rest.response-cache}:
 * content type, headers, body and the resource's entity tag. The strong {@code ETag} and the gzipped
 * body are not stored; the decoded response computes them again when first asked.
 */
final class RenderedResponseCodec implements ValueCodec<RenderedResponse> {

    static final RenderedResponseCodec INSTANCE = new RenderedResponseCodec();

    private RenderedResponseCodec() {}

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
            return new RenderedResponse(
                    contentType == null ? null : MediaType.parseMediaType(contentType), headers, body, resourceEtag);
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
