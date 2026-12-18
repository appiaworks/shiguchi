package dev.appiaworks.shiguchi.bff;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import dev.appiaworks.shiguchi.bff.session.BffSession;
import dev.appiaworks.shiguchi.bff.session.BffSessionKeys;
import dev.appiaworks.shiguchi.bff.session.MemoryBffSessionStore;
import dev.appiaworks.shiguchi.security.JwtPrincipalConverter;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.springframework.http.HttpCookie;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Cookie authentication over a memory session store with a real RS256 decoder, sessions picked at
 * random. Above the decoded-token cache's bound (10,000) the cost of signature checks shows how
 * much of the cache survives.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 5)
@Measurement(iterations = 5, time = 5)
@Fork(1)
@State(Scope.Benchmark)
public class BffAuthenticatorBenchmark {

    @Param({"1000", "12000", "30000"})
    public int sessions;

    private MemoryBffSessionStore store;
    private DefaultBffSessionAuthenticator authenticator;
    private ServerWebExchange[] exchanges;

    @Setup
    public void setUp() throws NoSuchAlgorithmException, JOSEException {
        Clock clock = Clock.systemUTC();
        Instant now = clock.instant();
        Instant expires = now.plus(Duration.ofHours(1));
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        ReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withPublicKey((RSAPublicKey) keys.getPublic())
                .build();
        BffProperties properties = new BffProperties();
        BffCookies cookies = new BffCookies(properties);
        store = new MemoryBffSessionStore(clock);
        authenticator = new DefaultBffSessionAuthenticator(
                store,
                cookies,
                properties,
                provider -> Mono.just(decoder),
                new JwtPrincipalConverter(null)::convert,
                clock);
        RSASSASigner signer = new RSASSASigner(keys.getPrivate());
        exchanges = new ServerWebExchange[sessions];
        for (int i = 0; i < sessions; i++) {
            String cookie = "session-" + i;
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader(JWSAlgorithm.RS256),
                    new JWTClaimsSet.Builder()
                            .subject("user-" + i)
                            .issueTime(Date.from(now))
                            .expirationTime(Date.from(expires))
                            .build());
            jwt.sign(signer);
            store.save(
                            new BffSession(
                                    BffSessionKeys.key(cookie),
                                    "user-" + i,
                                    "idp",
                                    "app",
                                    null,
                                    null,
                                    null,
                                    null,
                                    jwt.serialize(),
                                    expires,
                                    null,
                                    null,
                                    now,
                                    now,
                                    0),
                            Duration.ofHours(1))
                    .block();
            exchanges[i] = MockServerWebExchange.from(MockServerHttpRequest.get("/api/things")
                    .cookie(new HttpCookie(properties.getCookie().getName(), cookie)));
        }
        // Every session is decoded once, so the measurement starts from a full cache.
        for (ServerWebExchange exchange : exchanges) {
            if (authenticator.authenticate(exchange).block() == null) {
                throw new IllegalStateException("setup: a seeded session did not authenticate");
            }
        }
    }

    @TearDown
    public void tearDown() {
        store.close();
    }

    @Benchmark
    public Authentication authenticate() {
        return authenticator
                .authenticate(exchanges[ThreadLocalRandom.current().nextInt(exchanges.length)])
                .block();
    }
}
