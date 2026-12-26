package dev.appiaworks.shiguchi.graphql;

import java.util.function.Function;

/**
 * The gRPC form of {@link GroupedBatchLoader}: the call, its timeout and its error mapping are
 * {@link GrpcBatchLoader}'s ({@code loadItems}), so a grouped loader fails and times out exactly as a
 * by-id one.
 */
public class GrpcGroupedBatchLoader extends GroupedBatchLoader {

    private final GrpcBatchLoader source;
    private final String groupByJsonName;

    public GrpcGroupedBatchLoader(GrpcBatchLoader source, String groupByJsonName, int maxChildrenPerKey) {
        super(source::loadItems, groupByJsonName, maxChildrenPerKey);
        this.source = source;
        this.groupByJsonName = groupByJsonName;
    }

    @Override
    Function<Object, String> parentKeys() {
        return source.keyFunction(groupByJsonName);
    }
}
