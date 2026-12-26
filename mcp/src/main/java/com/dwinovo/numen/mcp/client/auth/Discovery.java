package com.dwinovo.numen.mcp.client.auth;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 找到该去哪登录(MCP 授权规范的发现两步):
 * <ol>
 *   <li>受保护资源元数据(RFC 9728):先读 401 的 {@code WWW-Authenticate} 里的 {@code resource_metadata},没有就探
 *       {@code /.well-known/oauth-protected-resource} 加上服务器路径、再不行去掉路径;里面写着授权服务器和能用的权限;</li>
 *   <li>授权服务器元数据(RFC 8414,OpenID Connect 的发现作后备):端点、PKCE、注册方式——按规范的顺序取。</li>
 * </ol>
 */
final class Discovery {

    private Discovery() {}

    /**
     * 受保护资源:要拿令牌用的规范资源地址、它信任的授权服务器、它说的最小权限。
     *
     * @param uri            RFC 8707 的规范资源地址:协议、主机(端口)、路径,没有片段、没有末尾斜杠
     * @param scopesSupported 元数据里的 {@code scopes_supported};没写是空
     */
    record Resource(String uri, String issuer, List<String> scopesSupported) {}

    static Resource resource(String serverUrl, String resourceMetadataUrl) throws Exception {
        URI server = validateEndpointUrl(serverUrl, "server");
        boolean allowLocal = isLoopbackHost(server.getHost());
        JsonObject metadata = null;
        Exception last = null;
        for (String candidate : candidates(serverUrl, resourceMetadataUrl)) {
            try {
                metadata = OAuthHttp.getJson(candidate);
                break;
            } catch (Exception failed) {
                last = failed;
            }
        }
        if (metadata == null) {
            throw new IllegalStateException("cannot find the server's protected resource metadata: " + last);
        }
        JsonArray servers = metadata.has("authorization_servers") && metadata.get("authorization_servers").isJsonArray()
                ? metadata.getAsJsonArray("authorization_servers") : new JsonArray();
        if (servers.isEmpty() || !servers.get(0).isJsonPrimitive()) {
            throw new IllegalStateException("no authorization_servers in the resource metadata");
        }
        List<String> scopes = new ArrayList<>();
        if (metadata.has("scopes_supported") && metadata.get("scopes_supported").isJsonArray()) {
            for (JsonElement s : metadata.getAsJsonArray("scopes_supported")) {
                if (s.isJsonPrimitive()) scopes.add(s.getAsString());
            }
        }
        String issuer = servers.get(0).getAsString();
        validateEndpointUrl(issuer, "authorization_servers", allowLocal);
        return new Resource(canonicalResource(serverUrl), issuer, List.copyOf(scopes));
    }

    /**
     * 授权服务器元数据,按 MCP 授权规范的顺序试发现地址(RFC 8414 把 well-known 插在主机与路径之间,OpenID Connect 的两种也试);
     * 它自报的 issuer 必须就是我们去找的那个(RFC 8414)。
     */
    static AuthorizationServer authorizationServer(String issuer) throws Exception {
        URI u = validateEndpointUrl(issuer, "issuer");
        boolean allowLocal = isLoopbackHost(u.getHost());
        String origin = u.getScheme() + "://" + u.getAuthority();
        String path = u.getPath() == null || u.getPath().equals("/") ? "" : u.getPath();
        List<String> urls = new ArrayList<>();
        urls.add(origin + "/.well-known/oauth-authorization-server" + path);
        urls.add(origin + "/.well-known/openid-configuration" + path);
        if (!path.isEmpty()) {
            urls.add(issuer + "/.well-known/openid-configuration");
        }
        Exception last = null;
        for (String url : urls) {
            com.google.gson.JsonObject raw;
            try {
                raw = OAuthHttp.getJson(url);
            } catch (Exception failed) {
                last = failed;
                continue;
            }
            AuthorizationServer metadata = AuthorizationServer.parse(raw, allowLocal);
            if (!issuer.equals(metadata.issuer())) {
                throw new IllegalStateException("the authorization server calls itself " + metadata.issuer()
                        + ", not " + issuer);
            }
            return metadata;
        }
        throw new IllegalStateException("cannot find the authorization server's metadata: " + last, last);
    }

    private static List<String> candidates(String serverUrl, String resourceMetadataUrl) {
        if (resourceMetadataUrl != null && !resourceMetadataUrl.isBlank()) {
            return List.of(validateResourceMetadataUrl(serverUrl, resourceMetadataUrl).toString());
        }
        URI u = validateEndpointUrl(serverUrl, "server");
        String root = u.getScheme() + "://" + u.getAuthority() + "/.well-known/oauth-protected-resource";
        String path = u.getPath();
        return path == null || path.isEmpty() || path.equals("/") ? List.of(root) : List.of(root + path, root);
    }

    /**
     * 校验 OAuth/MCP 端点网址:只允许 http/https,非回环主机强制使用 https。
     */
    static URI validateEndpointUrl(String rawUrl, String label) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException(label + " URL must not be blank");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.strip());
        } catch (IllegalArgumentException bad) {
            throw new IllegalArgumentException(label + " is not a valid URL: " + rawUrl, bad);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException(label + " must use http or https scheme, got: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException(label + " URL has no host: " + rawUrl);
        }
        if ("http".equals(scheme) && !isLoopbackHost(host)) {
            throw new IllegalArgumentException(label + " must use https for non-loopback host: " + host);
        }
        return uri;
    }

    /**
     * 校验发现的 OAuth/MCP 端点网址:在协议与 https 检查之外,远端服务器不得指向回环、链路本地或私网地址(防 SSRF)。
     */
    static URI validateEndpointUrl(String rawUrl, String label, boolean allowLocal) {
        URI uri = validateEndpointUrl(rawUrl, label);
        if (!allowLocal && isPrivateOrLocalHost(uri.getHost())) {
            throw new IllegalArgumentException(
                    label + " URL must not point to a loopback, link-local, or private host: "
                            + uri.getHost());
        }
        return uri;
    }

    /**
     * 校验受保护资源元数据地址:远端服务器不得将其指向回环、链路本地或私网地址(防 SSRF)。
     */
    static URI validateResourceMetadataUrl(String serverUrl, String resourceMetadataUrl) {
        URI server = validateEndpointUrl(serverUrl, "server");
        return validateEndpointUrl(resourceMetadataUrl, "resource_metadata", isLoopbackHost(server.getHost()));
    }

    static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String normalized = stripBrackets(host).toLowerCase(Locale.ROOT);
        if ("localhost".equals(normalized) || "127.0.0.1".equals(normalized) || "::1".equals(normalized)) {
            return true;
        }
        if (isIpLiteral(normalized)) {
            try {
                return InetAddress.getByName(normalized).isLoopbackAddress();
            } catch (UnknownHostException ignored) {
                return false;
            }
        }
        return false;
    }

    static boolean isPrivateOrLocalHost(String host) {
        if (host == null) {
            return true;
        }
        String normalized = stripBrackets(host).toLowerCase(Locale.ROOT);
        if ("localhost".equals(normalized) || normalized.endsWith(".localhost") || normalized.endsWith(".local")) {
            return true;
        }
        if (isIpLiteral(normalized)) {
            try {
                return isRestrictedAddress(InetAddress.getByName(normalized));
            } catch (UnknownHostException ignored) {
                return true;
            }
        }
        try {
            for (InetAddress addr : InetAddress.getAllByName(normalized)) {
                if (isRestrictedAddress(addr)) {
                    return true;
                }
            }
        } catch (UnknownHostException ignored) {
            return false;
        }
        return false;
    }

    private static boolean isRestrictedAddress(InetAddress addr) {
        byte[] bytes = addr.getAddress();
        boolean uniqueLocalIpv6 = bytes.length == 16 && (bytes[0] & 0xFE) == 0xFC;
        return addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isAnyLocalAddress()
                || uniqueLocalIpv6;
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        if (host.isEmpty()) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if ((c < '0' || c > '9') && c != '.') {
                return false;
            }
        }
        return true;
    }

    /** RFC 8707 的规范资源地址:协议与主机小写,路径照旧,没有片段、没有末尾斜杠。 */
    static String canonicalResource(String url) {
        URI u = URI.create(url);
        String s = u.getScheme().toLowerCase() + "://" + u.getAuthority().toLowerCase()
                + (u.getPath() == null ? "" : u.getPath());
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
