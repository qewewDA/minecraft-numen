package com.dwinovo.numen.mcp.client.auth;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * 授权服务器元数据(RFC 8414),只取我们用到的字段。
 *
 * @param registrationEndpoint        动态注册端点;没有是 null
 * @param codeChallengeMethods        {@code code_challenge_methods_supported};没写是空
 * @param issuerInResponses           {@code authorization_response_iss_parameter_supported}(RFC 9207)
 * @param clientIdMetadataDocuments   {@code client_id_metadata_document_supported}
 */
record AuthorizationServer(String issuer, String authorizationEndpoint, String tokenEndpoint,
                           String registrationEndpoint, List<String> codeChallengeMethods,
                           boolean issuerInResponses, boolean clientIdMetadataDocuments) {

    /** issuer、authorization_endpoint、token_endpoint 缺了就是格式不对。 */
    static AuthorizationServer parse(JsonObject json) throws OAuthException {
        String issuer = endpoint(json, "issuer", true, true);
        boolean allowLocal = Discovery.isLoopbackHost(URI.create(issuer.strip()).getHost());
        return parse(json, allowLocal);
    }

    /** 按是否允许回环/私网地址校验各发现端点(远端服务器传入 false 以防 SSRF)。 */
    static AuthorizationServer parse(JsonObject json, boolean allowLocal) throws OAuthException {
        List<String> methods = new ArrayList<>();
        if (json.has("code_challenge_methods_supported") && json.get("code_challenge_methods_supported").isJsonArray()) {
            for (JsonElement method : json.getAsJsonArray("code_challenge_methods_supported")) {
                if (method.isJsonPrimitive()) {
                    methods.add(method.getAsString());
                }
            }
        }
        return new AuthorizationServer(
                endpoint(json, "issuer", true, allowLocal),
                endpoint(json, "authorization_endpoint", true, allowLocal),
                endpoint(json, "token_endpoint", true, allowLocal),
                endpoint(json, "registration_endpoint", false, allowLocal),
                List.copyOf(methods),
                flag(json, "authorization_response_iss_parameter_supported"),
                flag(json, "client_id_metadata_document_supported"));
    }

    private static String endpoint(JsonObject json, String name, boolean isRequired, boolean allowLocal)
            throws OAuthException {
        String value = isRequired ? required(json, name) : OAuthHttp.string(json, name);
        if (value == null) {
            return null;
        }
        try {
            Discovery.validateEndpointUrl(value, name, allowLocal);
        } catch (IllegalArgumentException unsafe) {
            throw new OAuthException("unsafe " + name + " in authorization server metadata: " + unsafe.getMessage());
        }
        return value;
    }

    private static String required(JsonObject json, String name) throws OAuthException {
        String value = OAuthHttp.string(json, name);
        if (value == null) {
            throw new OAuthException("the authorization server metadata has no \"" + name + "\"");
        }
        return value;
    }

    private static boolean flag(JsonObject json, String name) {
        return json.has(name) && json.get(name).isJsonPrimitive() && json.get(name).getAsJsonPrimitive().isBoolean()
                && json.get(name).getAsBoolean();
    }
}
