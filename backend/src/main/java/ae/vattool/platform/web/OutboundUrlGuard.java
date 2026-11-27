package ae.vattool.platform.web;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Checks a URL a user gave us before the server calls it. Without this, a webhook or connector could
 * be pointed at internal services or the cloud metadata address, and the server would fetch them.
 * Only development turns it off, to reach local stubs.
 */
@Component
public class OutboundUrlGuard {

    private final boolean allowInternal;
    private final Set<String> allowedOrigins;

    /**
     * @param allowedOrigins exact origins (scheme, host and port, such as {@code http://localhost:18097}) that
     *                       pass even though they are internal. The public demo uses this to reach its own stub
     *                       server and nothing else, instead of turning the guard off.
     */
    public OutboundUrlGuard(@Value("${app.outbound.allow-internal:false}") boolean allowInternal,
                            @Value("${app.outbound.allowed-origins:}") List<String> allowedOrigins) {
        this.allowInternal = allowInternal;
        this.allowedOrigins = allowedOrigins.stream()
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> origin(URI.create(s)))
                .collect(Collectors.toUnmodifiableSet());
    }

    public void check(String url) {
        URI uri;
        try {
            uri = URI.create(url == null ? "" : url.trim());
        } catch (IllegalArgumentException e) {
            throw DomainException.invalid("URL_INVALID", "That is not a valid URL");
        }
        if (uri.getHost() == null || uri.getScheme() == null) {
            throw DomainException.invalid("URL_INVALID", "That is not a valid URL");
        }
        if (allowInternal || (uri.getRawUserInfo() == null && allowedOrigins.contains(origin(uri)))) {
            return;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw DomainException.invalid("URL_NOT_HTTPS", "The URL must use HTTPS");
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                if (isInternal(address)) {
                    throw DomainException.invalid("URL_INTERNAL", "The URL points at an internal address");
                }
            }
        } catch (UnknownHostException e) {
            throw DomainException.invalid("URL_UNRESOLVED", "That host name cannot be resolved");
        }
    }

    /** Scheme, host and port, lower-cased, with the scheme's default port filled in. */
    private static String origin(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort() != -1 ? uri.getPort() : "https".equals(scheme) ? 443 : "http".equals(scheme) ? 80 : -1;
        return scheme + "://" + host + ":" + port;
    }

    static boolean isInternal(InetAddress a) {
        return a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isAnyLocalAddress() || a.isMulticastAddress()
                || isUniqueLocalV6(a) || isCarrierGradeNat(a);
    }

    private static boolean isUniqueLocalV6(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 16 && (b[0] & 0xFE) == 0xFC;
    }

    private static boolean isCarrierGradeNat(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 4 && (b[0] & 0xFF) == 100 && (b[1] & 0xC0) == 64;
    }
}
