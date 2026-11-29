package cn.geodata.sso.http;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared plumbing for the HTTP regression suite.
 *
 * <p>Why a real port and a real HTTP client instead of MockMvc: five of the six P0 defects the
 * quality review found are invisible to MockMvc - {@code {noop}} client secrets are resolved by
 * the SAS filter, cookies ({@code CASTGC}/{@code JSESSIONID}) only materialise in a real servlet
 * container, and a 302 with the ticket in {@code Location} is the actual attack surface. Testing
 * them through the same channel a browser uses is the point (task completion criterion 2).
 */
final class HttpRegressionSupport {

    private HttpRegressionSupport() {
    }

    /** A client with its own cookie jar, so session-dependent flows behave like one browser. */
    static HttpClient newClient() {
        CookieManager jar = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        return HttpClient.newBuilder()
                .cookieHandler(jar)
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    static URI uri(int port, String path) {
        return URI.create("http://localhost:" + port + path);
    }

    static HttpResponse<String> get(HttpClient client, int port, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(port, path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> postForm(HttpClient client, int port, String path,
                                         Map<String, String> form) throws Exception {
        return postForm(client, port, path, form, null);
    }

    static HttpResponse<String> postForm(HttpClient client, int port, String path,
                                         Map<String, String> form, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(port, path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formEncode(form)));
        if (headers != null) {
            headers.forEach(b::header);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> postFormBasicAuth(HttpClient client, int port, String path,
                                                  String clientId, String clientSecret,
                                                  Map<String, String> form) throws Exception {
        String basic = Base64.getEncoder().encodeToString(
                (clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(port, path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Authorization", "Basic " + basic)
                .POST(HttpRequest.BodyPublishers.ofString(formEncode(form)));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String formEncode(Map<String, String> form) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    static Map<String, String> form(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse("");
    }

    /** Extracts a named cookie value from a Set-Cookie header, or null. */
    static String cookieValue(HttpResponse<?> response, String name) {
        for (String setCookie : response.headers().allValues("set-cookie")) {
            String pair = setCookie.split(";", 2)[0];
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).trim().equals(name)) {
                return pair.substring(eq + 1).trim();
            }
        }
        return null;
    }

    /** The raw Set-Cookie header for one cookie name, so attribute assertions are possible. */
    static String rawSetCookie(HttpResponse<?> response, String name) {
        for (String setCookie : response.headers().allValues("set-cookie")) {
            if (setCookie.trim().startsWith(name + "=")) {
                return setCookie;
            }
        }
        return "";
    }
}
