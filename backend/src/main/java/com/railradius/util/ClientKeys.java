package com.railradius.util;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Optional;

/**
 * The key per-client limits count under. One IPv6 subscriber gets a whole /64 and can rotate through it freely, so an
 * IPv6 client is keyed by its /64 prefix; an IPv4 client by its full address. Many subscribers get a whole /48, 65,536
 * /64s, so an IPv6 client also has a network key, its /48 (GHSA-m28v-3g6m-6r3p).
 */
public final class ClientKeys {

    /** The privacy policy (legal.html → Search limit): an IP address is gone this long after its last search. */
    public static final long MAX_KEPT_SECONDS = 200;

    private static final char ZONE_SEPARATOR = '%';
    // The first 64 or 48 of an IPv6 address's 128 bits, as 16-bit groups
    private static final int CLIENT_PREFIX_GROUPS = 4;
    private static final String CLIENT_PREFIX_SUFFIX = "::/64";
    private static final int NETWORK_PREFIX_GROUPS = 3;
    private static final String NETWORK_PREFIX_SUFFIX = "::/48";

    private ClientKeys() {}

    /**
     * The key for a remote address: an IPv4 address unchanged, an IPv6 address as its /64 prefix in one canonical
     * spelling (e.g. {@code 2001:db8:1:2::/64}), an IPv4-mapped IPv6 address as the IPv4 address, anything else
     * unchanged. Parses literals only and never does a DNS lookup.
     */
    public static String rateLimitKey(String remoteAddr) {
        Optional<InetAddress> address = parsed(remoteAddr);
        if (address.isEmpty()) return remoteAddr;
        if (!(address.get() instanceof Inet6Address)) return address.get().getHostAddress();
        return prefix(address.get().getAddress(), CLIENT_PREFIX_GROUPS, CLIENT_PREFIX_SUFFIX);
    }

    /**
     * The key of the network a remote address is in: an IPv6 address's /48 prefix in one canonical spelling (e.g.
     * {@code 2001:db8:1::/48}), nothing for IPv4 (one address is one client there) or an unparsable address.
     */
    public static Optional<String> networkKey(String remoteAddr) {
        return parsed(remoteAddr)
                .filter(Inet6Address.class::isInstance)
                .map(address -> prefix(address.getAddress(), NETWORK_PREFIX_GROUPS, NETWORK_PREFIX_SUFFIX));
    }

    // An IPv4-mapped IPv6 literal parses as the IPv4 address
    private static Optional<InetAddress> parsed(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.indexOf(':') < 0) return Optional.empty();
        try {
            return Optional.of(InetAddress.ofLiteral(withoutBracketsAndZone(remoteAddr)));
        } catch (IllegalArgumentException notALiteral) {
            return Optional.empty();
        }
    }

    private static String withoutBracketsAndZone(String address) {
        String unbracketed = address.startsWith("[") && address.endsWith("]")
                ? address.substring(1, address.length() - 1)
                : address;
        int zoneIdx = unbracketed.indexOf(ZONE_SEPARATOR);
        return zoneIdx < 0 ? unbracketed : unbracketed.substring(0, zoneIdx);
    }

    private static String prefix(byte[] ipv6Bytes, int groups, String suffix) {
        StringBuilder key = new StringBuilder();
        for (int group = 0; group < groups; group++) {
            if (group > 0) key.append(':');
            int value = ((ipv6Bytes[2 * group] & 0xff) << 8) | (ipv6Bytes[2 * group + 1] & 0xff);
            key.append(Integer.toHexString(value));
        }
        return key.append(suffix).toString();
    }
}
