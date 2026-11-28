package dev.appiaworks.shiguchi.cache.store;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * A {@link RemoteCacheStore} over one Spring {@link org.springframework.cache.Cache}, such as a
 * {@code RedisCache}.
 *
 * <p><b>Reads</b> use the cache's async {@code retrieve} when it has one. That is decided once, here,
 * by a probe; a cache that refuses it is read with the blocking {@code get} on a blocking-capable
 * scheduler. Each read is bounded by {@link #READ_TIMEOUT} and continues on
 * {@link Schedulers#parallel()}, so the caller never runs on the client's I/O thread. After five
 * consecutive failures the store is skipped for five seconds.
 *
 * <p><b>Writes</b> go through a {@link WriteLane}: in call order, never awaited.
 *
 * <p><b>Payloads</b> are the envelope format (a version byte, the lifetimes, the generation, the
 * epochs, then the codec's bytes), written as Base64 text so every value serializer keeps them
 * intact: the JDK one, a JSON one, or the string one. A read accepts {@code byte[]} too.
 *
 * <p><b>Epochs</b> are random nonces under {@code shiguchi:<ns>:<cache>:epoch:<name>}, cached
 * locally for one second. A missing epoch is initialised with {@code putIfAbsent} and the winning
 * value adopted, so an entry written under an evicted epoch never matches again. A bump writes a new
 * nonce through the lane and is used locally at once. One that fails is sent again on the next
 * {@link #epochs} call, and until it lands the remote value of that epoch is ignored.
 *
 * @param <V> the cached value
 */
public final class SpringCacheStore<V> implements RemoteCacheStore<V> {

    private static final Logger log = LoggerFactory.getLogger(SpringCacheStore.class);

    /** How long a read may take before it counts as a miss. */
    public static final Duration READ_TIMEOUT = Duration.ofMillis(250);

    static final long EPOCH_REFRESH_MILLIS = 1_000;
    static final int MAX_LOCAL_EPOCHS = 10_000;
    static final int GET_ALL_CONCURRENCY = 32;
    static final byte FORMAT = 1;
    private static final String PROBE_KEY = "shiguchi:probe";
    private static final SecureRandom NONCES = new SecureRandom();

    private final org.springframework.cache.Cache cache;
    private final String prefix;
    private final ValueCodec<V> codec;
    private final StoreErrors errors;
    private final LongSupplier clock;
    private final Duration timeout;
    private final Scheduler blocking;
    private final Breaker breaker;
    private final WriteLane lane;
    private final boolean asyncRetrieve;
    private final Cache<String, String> localEpochs;
    private final Map<String, PendingBump> pending = new ConcurrentHashMap<>();
    private final Set<String> unencodable = ConcurrentHashMap.newKeySet();

    /** A bump not yet handed to the cache. */
    private static final class PendingBump {
        final String nonce;
        final AtomicBoolean inFlight = new AtomicBoolean();

        PendingBump(String nonce) {
            this.nonce = nonce;
        }
    }

    /**
     * @param namespace the application's name; gateways with different names never share entries
     * @param errors where failures are counted; its cache name names this store in logs
     */
    public SpringCacheStore(
            org.springframework.cache.Cache cache, String namespace, ValueCodec<V> codec, StoreErrors errors) {
        this(cache, namespace, codec, errors, System::currentTimeMillis);
    }

    /**
     * @param clock the wall clock, in milliseconds, that the envelope lifetimes are compared with
     */
    public SpringCacheStore(
            org.springframework.cache.Cache cache,
            String namespace,
            ValueCodec<V> codec,
            StoreErrors errors,
            LongSupplier clock) {
        this(cache, namespace, codec, errors, clock, READ_TIMEOUT, WriteLane.CAPACITY, Schedulers.boundedElastic());
    }

    SpringCacheStore(
            org.springframework.cache.Cache cache,
            String namespace,
            ValueCodec<V> codec,
            StoreErrors errors,
            LongSupplier clock,
            Duration timeout,
            int laneCapacity,
            Scheduler blocking) {
        this.cache = cache;
        String ns = namespace == null || namespace.isBlank() ? "default" : namespace;
        this.prefix = "shiguchi:" + ns + ":" + cache.getName() + ":";
        this.codec = codec;
        this.errors = errors;
        this.clock = clock;
        this.timeout = timeout;
        this.blocking = blocking;
        this.breaker = new Breaker(clock);
        this.lane = new WriteLane(laneCapacity, errors, blocking, breaker::success, breaker::failure);
        this.asyncRetrieve = supportsRetrieve(cache);
        this.localEpochs = Caffeine.newBuilder()
                .maximumSize(MAX_LOCAL_EPOCHS)
                .expireAfterWrite(EPOCH_REFRESH_MILLIS, TimeUnit.MILLISECONDS)
                .ticker(() -> TimeUnit.MILLISECONDS.toNanos(clock.getAsLong()))
                .executor(Runnable::run)
                .build();
    }

    /** Whether {@code cache} serves {@code retrieve}; decided once, never revised at runtime. */
    static boolean supportsRetrieve(org.springframework.cache.Cache cache) {
        try {
            CompletableFuture<?> probe = cache.retrieve(PROBE_KEY);
            if (probe != null) probe.exceptionally(e -> null);
            return true;
        } catch (RuntimeException e) {
            // UnsupportedOperationException (the default; a RedisCache whose writer has no async
            // retrieval), IllegalStateException (a CaffeineCache without an async cache), or anything
            // else: the blocking get always works
            return false;
        }
    }

    /** Whether reads use the async {@code retrieve}. */
    boolean asyncRetrieve() {
        return asyncRetrieve;
    }

    /** Writes waiting in the lane. */
    int pendingWrites() {
        return lane.pending();
    }

    @Override
    public StoreErrors errors() {
        return errors;
    }

    @Override
    public String key(String fingerprint, String... parts) {
        return prefix + "v" + codec.version() + ":" + fingerprint + ":" + Hashing.sha256(parts);
    }

    String epochKey(String name) {
        return prefix + "epoch:" + name.length() + ":" + name;
    }

    // ------------------------------------------------------------------ reads

    @Override
    public Mono<Envelope<V>> get(String key) {
        return attempt(key)
                .onErrorResume(e -> Mono.empty())
                .flatMap(raw -> {
                    try {
                        return Mono.just(decode(raw));
                    } catch (RuntimeException e) {
                        errors.record("decode", e);
                        return Mono.empty();
                    }
                })
                .filter(envelope -> !envelope.expired(clock.getAsLong()));
    }

    @Override
    public Flux<Map.Entry<String, Envelope<V>>> getAll(Collection<String> keys) {
        return Flux.fromIterable(keys)
                .flatMap(key -> get(key).map(envelope -> Map.entry(key, envelope)), GET_ALL_CONCURRENCY);
    }

    /**
     * The raw stored value, delivered on the parallel scheduler; empty on a miss. A failure is
     * recorded, counted by the breaker, and signalled as an error.
     */
    private Mono<Object> attempt(String key) {
        return Mono.defer(() -> {
                    if (!breaker.allow()) {
                        errors.record("breaker", null);
                        return Mono.<Object>error(new IllegalStateException("store skipped: circuit open"));
                    }
                    return read(key)
                            .timeout(timeout)
                            .doOnSuccess(v -> breaker.success())
                            .doOnError(e -> {
                                errors.record(e instanceof TimeoutException ? "timeout" : "get", e);
                                breaker.failure();
                            });
                })
                .publishOn(Schedulers.parallel());
    }

    private Mono<Object> read(Object key) {
        if (asyncRetrieve) {
            return Mono.defer(() -> {
                        CompletableFuture<?> future = cache.retrieve(key);
                        return future == null ? Mono.empty() : Mono.fromFuture(future);
                    })
                    .handle((value, sink) -> {
                        Object unwrapped = unwrap(value);
                        if (unwrapped != null) sink.next(unwrapped);
                    });
        }
        return Mono.fromCallable(() -> unwrap(cache.get(key))).subscribeOn(blocking);
    }

    private static Object unwrap(Object value) {
        return value instanceof org.springframework.cache.Cache.ValueWrapper w ? w.get() : value;
    }

    // ------------------------------------------------------------------ writes

    @Override
    public boolean put(String key, Envelope<V> envelope) {
        return accepted(enqueuePut(key, envelope));
    }

    @Override
    public Mono<Boolean> putAsync(String key, Envelope<V> envelope) {
        return Mono.fromFuture(enqueuePut(key, envelope));
    }

    @Override
    public boolean evict(String key) {
        return accepted(enqueueEvict(key));
    }

    @Override
    public Mono<Boolean> evictAsync(String key) {
        return Mono.fromFuture(enqueueEvict(key));
    }

    private CompletableFuture<Boolean> enqueuePut(String key, Envelope<V> envelope) {
        String payload;
        try {
            payload = Base64.getEncoder().encodeToString(encode(envelope));
        } catch (RuntimeException e) {
            errors.record("put", e);
            if (unencodable.add(String.valueOf(e.getMessage()))) {
                log.warn("Cache {}: cannot store a value: {}", errors.cache(), e.getMessage());
            }
            return CompletableFuture.completedFuture(false);
        }
        if (!breaker.allow()) {
            errors.record("breaker", null);
            return CompletableFuture.completedFuture(false);
        }
        return lane.submit(() -> cache.put(key, payload));
    }

    /**
     * Writes {@code envelope} under the epochs {@code epochNames} have when the write runs, ignoring the
     * envelope's own: resolved inside the write lane, so this write and every other write of this store
     * land in call order, an evict after it included. Completes with true once handed to the cache;
     * false when the value cannot be encoded, the lane is full, or the epochs cannot be read.
     */
    public Mono<Boolean> putCurrent(String key, List<String> epochNames, Envelope<V> envelope) {
        byte[] value;
        try {
            value = envelope.value() == null ? null : codec.encode(envelope.value());
        } catch (RuntimeException e) {
            errors.record("put", e);
            if (unencodable.add(String.valueOf(e.getMessage()))) {
                log.warn("Cache {}: cannot store a value: {}", errors.cache(), e.getMessage());
            }
            return Mono.just(false);
        }
        if (!breaker.allow()) {
            errors.record("breaker", null);
            return Mono.just(false);
        }
        List<String> names = List.copyOf(epochNames);
        return Mono.fromFuture(lane.submit(() -> {
            List<String> epochs = epochs(names).block(timeout.multipliedBy(names.size() + 1L));
            if (epochs == null) throw new IllegalStateException("epochs unavailable");
            byte[] bytes = format(
                    envelope.storedAtMillis(),
                    envelope.freshUntilMillis(),
                    envelope.staleUntilMillis(),
                    envelope.generation(),
                    epochs,
                    value);
            cache.put(key, Base64.getEncoder().encodeToString(bytes));
        }));
    }

    private CompletableFuture<Boolean> enqueueEvict(String key) {
        if (!breaker.allow()) {
            errors.record("breaker", null);
            return CompletableFuture.completedFuture(false);
        }
        return lane.submit(() -> cache.evict(key));
    }

    /** False when the write is known to be refused: dropped, unencodable, or already failed. */
    private static boolean accepted(CompletableFuture<Boolean> done) {
        return !done.isDone() || done.join();
    }

    // ------------------------------------------------------------------ epochs

    @Override
    public Mono<List<String>> epochs(List<String> names) {
        if (names.isEmpty()) return Mono.just(List.of());
        pending.forEach(this::send);
        return Flux.fromIterable(names)
                .flatMapSequential(this::epoch)
                .collectList()
                .onErrorResume(e -> Mono.empty());
    }

    private Mono<String> epoch(String name) {
        PendingBump bump = pending.get(name);
        if (bump != null) return Mono.just(bump.nonce);
        String local = localEpochs.getIfPresent(name);
        if (local != null) return Mono.just(local);
        String key = epochKey(name);
        return attempt(key)
                .map(SpringCacheStore::nonce)
                .switchIfEmpty(Mono.defer(() -> initialise(key)))
                .map(nonce -> {
                    PendingBump since = pending.get(name);
                    if (since != null) return since.nonce;
                    localEpochs.put(name, nonce);
                    return nonce;
                });
    }

    /** Writes a new nonce unless another instance got there first; returns whichever won. */
    private Mono<String> initialise(String key) {
        String nonce = newNonce();
        return Mono.fromCallable(() -> {
                    org.springframework.cache.Cache.ValueWrapper existing = cache.putIfAbsent(key, nonce);
                    return existing == null || existing.get() == null ? nonce : nonce(existing.get());
                })
                .subscribeOn(blocking)
                .timeout(timeout)
                .doOnSuccess(v -> breaker.success())
                .doOnError(e -> {
                    errors.record(e instanceof TimeoutException ? "timeout" : "put", e);
                    breaker.failure();
                })
                .publishOn(Schedulers.parallel());
    }

    @Override
    public void bump(String name) {
        PendingBump bump = new PendingBump(newNonce());
        pending.put(name, bump);
        localEpochs.put(name, bump.nonce);
        send(name, bump);
    }

    private void send(String name, PendingBump bump) {
        if (!bump.inFlight.compareAndSet(false, true)) return;
        if (!breaker.allow()) {
            errors.record("breaker", null);
            bump.inFlight.set(false);
            return;
        }
        lane.submit(() -> cache.put(epochKey(name), bump.nonce)).thenAccept(ok -> {
            if (ok) {
                localEpochs.put(name, bump.nonce);
                pending.remove(name, bump);
            } else {
                bump.inFlight.set(false);
            }
        });
    }

    private static String nonce(Object stored) {
        if (stored instanceof String s) return s;
        if (stored instanceof byte[] b) return new String(b, StandardCharsets.UTF_8);
        throw new IllegalStateException(
                "not an epoch nonce: " + stored.getClass().getName());
    }

    private static String newNonce() {
        byte[] bytes = new byte[16];
        NONCES.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    // ------------------------------------------------------------------ envelope format

    byte[] encode(Envelope<V> envelope) {
        return format(
                envelope.storedAtMillis(),
                envelope.freshUntilMillis(),
                envelope.staleUntilMillis(),
                envelope.generation(),
                envelope.epochs(),
                envelope.value() == null ? null : codec.encode(envelope.value()));
    }

    private static byte[] format(
            long storedAt, long freshUntil, long staleUntil, long generation, List<String> epochs, byte[] value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(FORMAT);
            out.writeLong(storedAt);
            out.writeLong(freshUntil);
            out.writeLong(staleUntil);
            out.writeLong(generation);
            out.writeInt(epochs.size());
            for (String epoch : epochs) out.writeUTF(epoch);
            if (value == null) {
                out.writeBoolean(false);
            } else {
                out.writeBoolean(true);
                out.writeInt(value.length);
                out.write(value);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    Envelope<V> decode(Object stored) {
        byte[] bytes = ValueCodec.bytes(stored);
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int format = in.readUnsignedByte();
            if (format != FORMAT) throw new IOException("unknown envelope format " + format);
            long storedAt = in.readLong();
            long freshUntil = in.readLong();
            long staleUntil = in.readLong();
            long generation = in.readLong();
            int n = in.readInt();
            if (n < 0) throw new IOException("negative epoch count");
            List<String> epochs = new ArrayList<>(n);
            for (int i = 0; i < n; i++) epochs.add(in.readUTF());
            V value = null;
            if (in.readBoolean()) {
                int length = in.readInt();
                byte[] payload = in.readNBytes(length);
                if (payload.length != length) throw new IOException("truncated payload");
                value = codec.decode(payload);
            }
            return new Envelope<>(value, storedAt, freshUntil, staleUntil, epochs, generation);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
