package dev.appiaworks.shiguchi.graphql.push;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;
import dev.appiaworks.protobuf.extras.serde.JsonFactories;
import dev.appiaworks.shiguchi.cursus.PushEvent;
import dev.appiaworks.shiguchi.cursus.PushSubscriptions;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import graphql.schema.DataFetcher;
import graphql.schema.DataFetchingEnvironment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Flux;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The fetcher behind one namespace's subscription field: {@code topic} names the topic within the
 * namespace, {@code after} the id to resume from. Returns a {@code Flux} of envelopes, which
 * graphql-java delivers one {@code next} frame each; the caller is the security context's
 * {@code Authentication}, as for every other field. The optional {@code origin} is the
 * subscriber's own origin id: events published with the same origin are not delivered to it.
 */
final class PushGraphQlDataFetcher implements DataFetcher<Object> {

    static final String TRANSPORT = "graphql";
    // Jackson 3 sorts properties alphabetically and rejects trailing tokens by default; Jackson 2 did
    // neither, so both stay off. The factory carries Jackson 2's read limits and number handling.
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactories.create())
            .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final PushGraphQlContributor.Field field;
    private final PushSubscriptions subscriptions;
    private final SerdeSelector serde;
    // The brokers hand one event instance to every subscriber, so keying by identity (weakKeys)
    // renders it once. Nothing in the envelope depends on the subscriber: the field selection is
    // applied to it afterwards. Weak values too, so a history that keeps events keeps no envelopes.
    private final Cache<PushEvent, Map<String, Object>> envelopes =
            Caffeine.newBuilder().weakKeys().weakValues().build();

    PushGraphQlDataFetcher(PushGraphQlContributor.Field field, PushSubscriptions subscriptions, SerdeSelector serde) {
        this.field = field;
        this.subscriptions = subscriptions;
        this.serde = serde;
    }

    @Override
    public Object get(DataFetchingEnvironment env) {
        String topic = env.getArgument("topic");
        String after = env.getArgument("after");
        String origin = env.getArgument("origin");
        String full = field.namespace() + ":" + (topic == null ? "" : topic.trim());
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(Optional::ofNullable)
                .defaultIfEmpty(Optional.<Authentication>empty())
                .flatMapMany(auth ->
                        subscriptions.open(TRANSPORT, auth.orElse(null), List.of(full), null, after, null, origin))
                .handle((event, sink) -> {
                    try {
                        sink.next(envelope(event));
                    } catch (Exception e) {
                        sink.error(new IllegalStateException(
                                "push event " + event.id() + " on " + event.topic() + " cannot be rendered: "
                                        + e.getMessage(),
                                e));
                    }
                });
    }

    /** Overload for tests and other callers that already hold the caller. */
    Flux<Map<String, Object>> stream(Authentication auth, String topic, String after) {
        return subscriptions
                .open(TRANSPORT, auth, List.of(field.namespace() + ":" + topic), null, after)
                .handle((event, sink) -> {
                    try {
                        sink.next(envelope(event));
                    } catch (Exception e) {
                        sink.error(e);
                    }
                });
    }

    /** The envelope of {@code e}, unmodifiable and shared by the subscribers of this field. */
    Map<String, Object> envelope(PushEvent e) throws Exception {
        try {
            return envelopes.get(e, this::render);
        } catch (RenderFailure failure) {
            throw (Exception) failure.getCause();
        }
    }

    /** A failure is not cached: each subscriber gets the error. */
    private Map<String, Object> render(PushEvent e) {
        try {
            return build(e);
        } catch (Exception failure) {
            throw new RenderFailure(failure);
        }
    }

    private static final class RenderFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        RenderFailure(Exception cause) {
            super(cause);
        }
    }

    private Map<String, Object> build(PushEvent e) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", e.id());
        out.put("topic", e.topic().toString());
        out.put("time", e.time().toString());
        out.put("key", e.key());
        List<Map<String, Object>> attributes = new ArrayList<>(e.attributes().size());
        for (Map.Entry<String, String> a : e.attributes().entrySet()) {
            attributes.add(Map.of("key", a.getKey(), "value", a.getValue()));
        }
        out.put("attributes", Collections.unmodifiableList(attributes));
        out.put("payload", readOnly(payload(e)));
        return Collections.unmodifiableMap(out);
    }

    /** Read-only views all the way down, so nothing can change what another subscriber is sent. */
    private static Object readOnly(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>(map.size());
            map.forEach((k, v) -> copy.put(k, readOnly(v)));
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            list.forEach(v -> copy.add(readOnly(v)));
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    private Object payload(PushEvent e) throws Exception {
        if (field.payload() == null) {
            return JSON.readValue(e.data(), Object.class);
        }
        DynamicMessage message;
        boolean asSent = e.typed() && e.typeUrl().endsWith("/" + field.payload().getFullName());
        if (asSent) {
            message = DynamicMessage.parseFrom(field.payload(), e.proto());
        } else {
            DynamicMessage.Builder builder = DynamicMessage.newBuilder(field.payload());
            JsonFormat.parser().ignoringUnknownFields().merge(new String(e.data(), StandardCharsets.UTF_8), builder);
            message = builder.build();
        }
        return serde.serializeToMapProjected(message, field.payload(), field.context(), null);
    }
}
