package mk.ripp.net;

import java.net.*;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.Locale;
import java.util.stream.Stream;

/** Enforce public DNS answers on fresh lookups too, including reconnects after DNS cache expiry. */
public final class PublicDns extends InetAddressResolverProvider {
    private static volatile boolean installed;
    private static volatile boolean publicOnly;

    public String name() { return "ripp"; }

    public InetAddressResolver get(Configuration config) {
        var system = config.builtinResolver();
        installed = true;
        return new InetAddressResolver() {
            public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
                var addresses = system.lookupByName(host, policy);
                return publicOnly ? addresses.filter(PublicDns::routable) : addresses;
            }

            public String lookupByAddress(byte[] address) throws UnknownHostException {
                return system.lookupByAddress(address);
            }
        };
    }

    private static boolean routable(InetAddress ip) {
        if (ip.isAnyLocalAddress() || ip.isLoopbackAddress() || ip.isSiteLocalAddress()
                || ip.isLinkLocalAddress() || ip.isMulticastAddress()) return false;
        byte[] bytes = ip.getAddress();
        int a = bytes[0] & 255, b = bytes[1] & 255, c = bytes[2] & 255;
        if (bytes.length == 16) {
            // Global unicast only, excluding transition, documentation and special prefixes.
            return (a & 0xe0) == 0x20 && !(a == 32 && (b == 2 || b == 1 &&
                    (c < 2 || c == 13 && (bytes[3] & 255) == 184))) && !(a == 63 && b == 255);
        }
        return a != 0 && a < 224 && !(a == 100 && b >= 64 && b < 128)
                && !(a == 192 && (b == 0 && (c == 0 || c == 2) || b == 88 && c == 99))
                && !(a == 198 && (b == 18 || b == 19 || b == 51 && c == 100))
                && !(a == 203 && b == 0 && c == 113);
    }

    public static URI tracker(URI url, String demoHost) {
        return tracker(url, demoHost, false);
    }

    public static URI configuredTracker(URI url) {
        return tracker(url, null, true);
    }

    private static URI tracker(URI url, String demoHost, boolean configured) {
        String host = url.getHost();
        int port = url.getPort();
        if (host == null || port == 0 || port > 65535 || url.getRawUserInfo() != null
                || url.getRawQuery() != null || url.getRawFragment() != null
                || !url.getRawPath().matches("(/[A-Za-z0-9_-]+)*/?") || host.contains("%")) {
            throw new IllegalArgumentException("Invalid tracker address");
        }
        host = host.toLowerCase(Locale.ROOT);
        boolean demo = demoHost != null && demoHost.equals(host) && "http".equalsIgnoreCase(url.getScheme());
        boolean fixedHttp = configured && "http".equalsIgnoreCase(url.getScheme());
        if (fixedHttp) {
            if (!routable(InetAddress.ofLiteral(host))) throw new IllegalArgumentException("Non-public address");
        } else if (demo) {
            InetAddress ip = InetAddress.ofLiteral(host);
            if (!ip.isLoopbackAddress() && !ip.isSiteLocalAddress()) throw new IllegalArgumentException("Invalid demo host");
        } else {
            if (!"https".equalsIgnoreCase(url.getScheme())) throw new IllegalArgumentException("HTTPS required");
            publicOnly = true;
            try {
                for (InetAddress ip : InetAddress.getAllByName(host)) {
                    if (!routable(ip)) throw new IllegalArgumentException("Non-public address");
                }
                // IP literals bypass the resolver but cannot change after validation.
                if (!installed) InetAddress.ofLiteral(host);
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("Cannot resolve tracker");
            }
        }
        String path = url.getRawPath();
        boolean http = demo || fixedHttp;
        String authority = host + (port < 0 || port == (http ? 80 : 443) ? "" : ":" + port);
        return URI.create((http ? "http://" : "https://") + authority + path + (path.endsWith("/") ? "" : "/"));
    }
}
