package dev.appiaworks.shiguchi.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import dev.appiaworks.shiguchi.config.ServiceDefinition;
import io.grpc.ManagedChannel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Channel ownership when a context is registered over another, or its registration fails. */
@DisplayName("ContextChannels")
class ContextChannelsTest {

    private static ServiceEndpointContext context(String name, ManagedChannel channel) {
        ServiceDefinition config = new ServiceDefinition();
        config.setName(name);
        return new ServiceEndpointContext(config, channel);
    }

    @Test
    @DisplayName("GIVEN a registered context WHEN putContext registers another under the same name "
            + "SHOULD return the displaced context")
    void given_registeredContext_when_putContextOverIt_should_returnPrevious() {
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        ServiceEndpointContext first = context("orders", mock(ManagedChannel.class));
        ServiceEndpointContext second = context("orders", mock(ManagedChannel.class));

        assertThat(registry.putContext(first)).isEmpty();
        assertThat(registry.putContext(second)).containsSame(first);
        assertThat(registry.contextByServiceName("orders")).containsSame(second);
    }

    @Test
    @DisplayName("GIVEN a registered context WHEN register installs a new one over it "
            + "SHOULD shut down the previous channel gracefully and leave the new channel open")
    void given_registeredContext_when_registerOverIt_should_shutDownPreviousChannel() {
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        ServiceEndpointContext previous = context("orders", mock(ManagedChannel.class));
        ServiceEndpointContext current = context("orders", mock(ManagedChannel.class));
        registry.registerContext(previous);

        ContextChannels.register(registry, current, c -> {});

        assertThat(registry.contextByServiceName("orders")).containsSame(current);
        verify(previous.getChannel()).shutdown();
        verify(previous.getChannel(), never()).shutdownNow();
        verifyNoInteractions(current.getChannel());
    }

    @Test
    @DisplayName("GIVEN route publication fails after registration WHEN register runs "
            + "SHOULD undo the registration, shut the new channel down and rethrow")
    void given_publicationFails_when_register_should_undoRegistrationAndShutDownChannel() {
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        ServiceEndpointContext ctx = context("orders", mock(ManagedChannel.class));

        assertThatThrownBy(() -> ContextChannels.register(registry, ctx, c -> {
                    throw new IllegalStateException("boom");
                }))
                .isInstanceOf(IllegalStateException.class);

        assertThat(registry.contextByServiceName("orders")).isEmpty();
        verify(ctx.getChannel()).shutdownNow();
    }

    @Test
    @DisplayName("GIVEN route publication fails over a registered context WHEN register runs "
            + "SHOULD put the previous context back, keep its channel open and shut the new channel down")
    void given_publicationFailsOverExistingContext_when_register_should_restorePrevious() {
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        ServiceEndpointContext previous = context("orders", mock(ManagedChannel.class));
        ServiceEndpointContext ctx = context("orders", mock(ManagedChannel.class));
        registry.registerContext(previous);

        assertThatThrownBy(() -> ContextChannels.register(registry, ctx, c -> {
                    throw new IllegalStateException("boom");
                }))
                .isInstanceOf(IllegalStateException.class);

        assertThat(registry.contextByServiceName("orders")).containsSame(previous);
        verifyNoInteractions(previous.getChannel());
        verify(ctx.getChannel()).shutdownNow();
    }

    @Test
    @DisplayName("GIVEN another context replaced the failed one WHEN restoreContext runs "
            + "SHOULD leave the live context registered")
    void given_otherContextRegistered_when_restoreContext_should_keepLiveContext() {
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        ServiceEndpointContext stale = context("orders", null);
        ServiceEndpointContext live = context("orders", null);
        registry.registerContext(live);

        assertThat(registry.restoreContext(stale, null)).isFalse();
        assertThat(registry.restoreContext(stale, context("orders", null))).isFalse();
        assertThat(registry.contextByServiceName("orders")).containsSame(live);
    }

    @Test
    @DisplayName("GIVEN old and new contexts share one channel WHEN releaseReplaced runs SHOULD not shut it down")
    void given_sharedChannel_when_releaseReplaced_should_notShutDown() {
        ManagedChannel shared = mock(ManagedChannel.class);

        ContextChannels.releaseReplaced(context("orders", shared), context("orders", shared));

        verifyNoInteractions(shared);
    }

    @Test
    @DisplayName("GIVEN a discarded context shares the serving context's channel WHEN releaseUnused runs "
            + "SHOULD leave the channel open")
    void given_sharedChannel_when_releaseUnused_should_notShutDown() {
        ManagedChannel shared = mock(ManagedChannel.class);

        ContextChannels.releaseUnused(context("orders", shared), context("orders", shared));

        verifyNoInteractions(shared);
    }

    @Test
    @DisplayName("GIVEN contexts without a channel (REST_DOWNSTREAM) WHEN released SHOULD do nothing")
    void given_channellessContexts_when_released_should_doNothing() {
        ContextChannels.releaseReplaced(context("orders", null), context("orders", null));
        ContextChannels.releaseUnused(context("orders", null));
        ContextChannels.releaseUnused(null);
    }

    @Test
    @DisplayName("GIVEN registered contexts WHEN the registry is destroyed "
            + "SHOULD shut every channel down and force the ones that do not terminate in time")
    void given_registeredContexts_when_registryDestroyed_should_shutDownChannels() throws Exception {
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        ManagedChannel graceful = mock(ManagedChannel.class);
        ManagedChannel stuck = mock(ManagedChannel.class);
        org.mockito.Mockito.when(graceful.awaitTermination(
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(true);
        registry.registerContext(context("orders", graceful));
        registry.registerContext(context("billing", stuck));

        registry.destroy();

        verify(graceful).shutdown();
        verify(graceful, never()).shutdownNow();
        verify(stuck).shutdown();
        verify(stuck).shutdownNow();
    }
}
