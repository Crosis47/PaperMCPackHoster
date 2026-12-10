package crosis47.minecraft.papermcpackhoster;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;

final class PackDownloadUrls {
    private final int port;
    private final URI publicUrl;
    private final String prefix;

    PackDownloadUrls(int port, String override) {
        this.port = port;
        publicUrl = override.isBlank() ? null : parsePublicUrl(override.strip());
        var path = publicUrl == null ? "" : publicUrl.getRawPath();
        prefix = (path.endsWith("/") ? path.substring(0, path.length() - 1) : path) + "/packs/";
    }

    String prefix() {
        return prefix;
    }

    URI baseUrl(InetSocketAddress host) {
        if (publicUrl != null) {
            return publicUrl;
        }
        if (host == null) {
            return null;
        }
        try {
            return new URI("http", null, host.getHostString(), port, null, null, null);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    URI downloadUrl(URI base, String packPath) {
        // Both the configured prefix and the UUID/SHA-1 route are already safe as raw path segments.
        return URI.create(base.getScheme() + "://" + base.getRawAuthority() + prefix + packPath);
    }

    private static URI parsePublicUrl(String value) {
        var uri = URI.create(value);
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("public-url must be an HTTP or HTTPS base URL.");
        }
        if (uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")) {
            throw new IllegalArgumentException("public-url explicit port must be between 1 and 65535.");
        }
        var path = uri.getRawPath();
        if (!path.matches("[/A-Za-z0-9._~-]*") || path.contains("//")) {
            throw new IllegalArgumentException("public-url path must use unreserved URL characters and single slashes.");
        }
        for (var segment : path.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("public-url path must not contain dot segments.");
            }
        }
        return uri;
    }
}
