package dev.appiaworks.shiguchi.config;

import java.util.ArrayList;
import java.util.List;

/**
 * Picks the client address out of a forwarded-for header. A proxy appends the peer it saw to the
 * right, so the entries a client wrote itself are on the left and cannot be trusted: with {@code n}
 * trusted proxies in front of the gateway, the client is the {@code n}-th entry from the right.
 */
public final class ForwardedClientIp {

    private ForwardedClientIp() {}

    /**
     * @param values every value of the header, in order (one header line may hold a comma list)
     * @param trustedProxies proxies in front of the gateway that append to the header; below 1 counts as 1
     * @return the client address, or null when the header holds none
     */
    public static String pick(List<String> values, int trustedProxies) {
        if (values == null || values.isEmpty()) return null;
        List<String> entries = new ArrayList<>();
        for (String value : values) {
            if (value == null) continue;
            for (String part : value.split(",")) {
                String entry = part.trim();
                if (!entry.isEmpty()) entries.add(entry);
            }
        }
        if (entries.isEmpty()) return null;
        // Fewer entries than proxies: the leftmost is as far as the chain can vouch.
        return entries.get(Math.max(0, entries.size() - Math.max(1, trustedProxies)));
    }
}
