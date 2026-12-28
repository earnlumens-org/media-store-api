package org.earnlumens.mediastore.infrastructure.tenant;

import org.earnlumens.mediastore.domain.user.model.User;
import org.earnlumens.mediastore.infrastructure.security.jwt.JwtUtils;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.util.UriComponents;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The public host as this service sees it behind the edge Worker and Cloud Run (OBS-I18D8-NB-04).
 * It needs the real Tomcat: {@link VisitorHostFilter} and any forwarded-header support are registered
 * by the embedded server, outside the security chain that the MockMvc tests load.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class VisitorHostHttpIntegrationTest {

    @LocalServerPort private int port;
    @Autowired private JwtUtils jwtUtils;

    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    /** Cloud Run rewrites X-Forwarded-* from its own host: only the Worker's X-Visitor-* may decide the origin. */
    @Test
    void loginStart_usesTheVisitorHost_andIgnoresTheForwardedHeaders() throws Exception {
        HttpResponse<String> response = send(get("/oauth2/authorization/x")
                .header("X-Visitor-Host", "earnlumens.org").header("X-Visitor-Proto", "https")
                .header("X-Forwarded-Host", "internal.a.run.app").header("X-Forwarded-Proto", "http")
                .header("X-Forwarded-Prefix", "/other")
                .header("Forwarded", "host=internal.a.run.app;proto=http"));

        assertThat(response.statusCode()).isEqualTo(302);
        UriComponents location = UriComponentsBuilder.fromUriString(location(response)).build();
        assertThat(location.getHost()).isEqualTo("x.com");
        assertThat(URLDecoder.decode(location.getQueryParams().getFirst("redirect_uri"), StandardCharsets.UTF_8))
                .isEqualTo("https://earnlumens.org/login/oauth2/code/x");
        assertThat(response.headers().firstValue("Set-Cookie").orElseThrow())
                .startsWith("JSESSIONID=").contains("; HttpOnly");
    }

    @Test
    void failedCallback_returnsToTheSiteWith302() throws Exception {
        HttpResponse<String> response = send(get("/login/oauth2/code/x?code=unknown&state=unknown")
                .header("X-Visitor-Host", "earnlumens.org").header("X-Visitor-Proto", "https"));

        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(location(response)).isEqualTo("http://localhost:3000/oauth2/callback?error=oauth_state_expired");
    }

    @Test
    void theTenant_comesFromTheVisitorHost_neverFromTheForwardedHeaders() throws Exception {
        HttpResponse<String> response = send(get("/public/tenant/visitor")
                .header("X-Visitor-Host", "nobody.earnlumens.org").header("X-Visitor-Proto", "https")
                .header("X-Forwarded-Host", "earnlumens.org").header("Forwarded", "host=earnlumens.org;proto=https"));

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("tenant_not_found");
    }

    /** Routes that read a JSON object refuse a form instead of taking its fields. */
    @Test
    void aFormBody_isAnUnsupportedMediaType() throws Exception {
        User user = new User();
        user.setOauthUserId("form-user");
        user.setUsername("form-user");
        HttpRequest.Builder request = get("/api/uploads/complete")
                .header("X-Visitor-Host", "earnlumens.org").header("X-Visitor-Proto", "https")
                .header("Authorization", "Bearer " + jwtUtils.generateJwtToken(user));

        assertThat(send(request.header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("uploadId=none"))).statusCode()).isEqualTo(415);
        assertThat(send(request.setHeader("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"uploadId\":\"\"}"))).statusCode()).isEqualTo(400);
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String location(HttpResponse<String> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }
}
