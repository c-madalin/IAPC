package ro.iapc.rag.ingestdynamic;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The SSRF checks (Story 2 Task 4). {@link #checkUrl} runs before any request: scheme, host allowlist, no user info.
 * {@link #resolve} runs when the HTTP client opens the connection: it resolves the host once, refuses the whole host
 * if any address is blocked, and returns those same addresses, so the client connects to what was checked. A DNS
 * answer that changes between check and connect can't slip a private address in.
 *
 * <p>The checks read the address bytes, never the host string, so {@code 2130706433}, {@code 0x7f.1} and
 * {@code ::ffff:127.0.0.1} are all caught as loopback.
 */
public class UrlGuard {

    /** Resolves a host name to its addresses. Tests swap in a fixed table, so no test asks real DNS. */
    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final boolean blockPrivateNetworks;
    private final boolean httpsOnly;
    private final Set<String> allowedDomains;
    private final HostResolver resolver;
    private final Predicate<InetAddress> blocked;

    public UrlGuard(DynamicIngestProperties properties) {
        this(properties, InetAddress::getAllByName);
    }

    public UrlGuard(DynamicIngestProperties properties, HostResolver resolver) {
        this(properties, resolver, UrlGuard::isBlocked);
    }

    /** For tests that fetch from a local server: {@code blocked} can let loopback through and keep every other rule. */
    UrlGuard(DynamicIngestProperties properties, HostResolver resolver, Predicate<InetAddress> blocked) {
        this.blockPrivateNetworks = properties.blockPrivateNetworks();
        this.httpsOnly = properties.httpsOnly();
        this.allowedDomains = Set.copyOf(properties.allowedDomains());
        this.resolver = resolver;
        this.blocked = blocked;
    }

    /** Checks everything that can be checked without DNS. Throws {@link BlockedUrlException} when refused. */
    public URI checkUrl(URI uri) {
        if (uri == null || !uri.isAbsolute()) {
            throw new BlockedUrlException("not an absolute URL: " + uri);
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !(scheme.equals("http") && !httpsOnly)) {
            throw new BlockedUrlException(
                    httpsOnly ? "only https URLs are allowed: " + uri : "only http and https URLs are allowed: " + uri);
        }
        if (uri.getRawUserInfo() != null) {
            throw new BlockedUrlException("URLs with user info are not allowed: " + redact(uri));
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BlockedUrlException("URL has no host: " + uri);
        }
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        if (!allowedDomains.contains(normalizedHost)) {
            throw new BlockedUrlException("host is not on the allowlist (rag.dynamic.allowed-domains): " + host);
        }
        return uri;
    }

    /**
     * Resolves {@code host} and returns its addresses if none is blocked. Called by the HTTP client's DNS hook, so the
     * connection goes to one of exactly these addresses.
     */
    public InetAddress[] resolve(String host) throws UnknownHostException {
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        if (!allowedDomains.contains(normalizedHost)) {
            throw new BlockedUrlException("host is not on the allowlist (rag.dynamic.allowed-domains): " + host);
        }
        InetAddress[] addresses = resolver.resolve(host);
        if (addresses == null || addresses.length == 0) {
            throw new UnknownHostException(host);
        }
        if (blockPrivateNetworks) {
            for (InetAddress address : addresses) {
                if (blocked.test(address)) {
                    throw new BlockedUrlException(
                            "host " + host + " resolves to a blocked address " + address.getHostAddress());
                }
            }
        }
        return addresses;
    }

    /**
     * True for addresses an ingestion request must never reach: unspecified, loopback, private (RFC 1918), carrier-grade
     * NAT, link-local (which holds the cloud metadata address 169.254.169.254), multicast, broadcast, IPv6 unique local
     * (fc00::/7) and site-local, and IPv4 addresses embedded in IPv6 forms.
     */
    public static boolean isBlocked(InetAddress address) {
        if (address instanceof Inet6Address v6) {
            byte[] b = v6.getAddress();
            InetAddress embedded = embeddedIpv4(b);
            if (embedded != null) {
                return isBlocked(embedded);
            }
            return v6.isAnyLocalAddress()
                    || v6.isLoopbackAddress()
                    || v6.isLinkLocalAddress()
                    || v6.isSiteLocalAddress()
                    || v6.isMulticastAddress()
                    || (b[0] & 0xfe) == 0xfc;
        }
        if (address instanceof Inet4Address v4) {
            byte[] b = v4.getAddress();
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            return v4.isAnyLocalAddress()
                    || v4.isLoopbackAddress()
                    || v4.isLinkLocalAddress()
                    || v4.isSiteLocalAddress()
                    || v4.isMulticastAddress()
                    || first == 0
                    || (first == 100 && second >= 64 && second <= 127)
                    || first >= 240;
        }
        return true;
    }

    /** The IPv4 address inside an IPv4-mapped (::ffff:a.b.c.d), IPv4-compatible (::a.b.c.d) or NAT64 address. */
    private static InetAddress embeddedIpv4(byte[] b) {
        boolean firstTenZero = true;
        for (int i = 0; i < 10; i++) {
            firstTenZero &= b[i] == 0;
        }
        boolean mapped = firstTenZero && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
        boolean compatible = firstTenZero && b[10] == 0 && b[11] == 0 && !allZero(b, 12, 16);
        boolean nat64 = (b[0] & 0xff) == 0x00
                && (b[1] & 0xff) == 0x64
                && (b[2] & 0xff) == 0xff
                && (b[3] & 0xff) == 0x9b
                && allZero(b, 4, 12);
        if (!mapped && !compatible && !nat64) {
            return null;
        }
        try {
            return InetAddress.getByAddress(new byte[] {b[12], b[13], b[14], b[15]});
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean allZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static String redact(URI uri) {
        return uri.getScheme() + "://***@" + uri.getHost();
    }
}
