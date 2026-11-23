package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.admin.AdminSecurity;

import java.net.InetSocketAddress;

class AdminConsoleSecurityTest {
    static final String KEY = "admin-key-0123456789-0123456789-0123456789";
    static final String BASE = "http://127.0.0.1:18080";

    static AdminSecurity security(
            DurableStoreTest.Fixture f,
            boolean enabled,
            String key,
            boolean secure,
            String origin) {
        var security =
                new AdminSecurity(
                        f.db,
                        new TransactionTemplate(
                                new DataSourceTransactionManager(f.db.getDataSource())),
                        new AdminAudit(f.db, new ObjectMapper()),
                        enabled,
                        key,
                        secure,
                        origin);
        ReflectionTestUtils.setField(security, "legacyLoginEnabled", true);
        ReflectionTestUtils.setField(
                security, "legacyAuthoritySource", "legacy login unit fixture");
        return security;
    }

    @Test
    void legacyLoginRequiresBothExplicitEnableAndAuthoritySource() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var security =
                    new AdminSecurity(
                            f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.db.getDataSource())),
                            new AdminAudit(f.db, new ObjectMapper()),
                            true,
                            KEY,
                            false,
                            BASE);
            rejected(HttpStatus.GONE, () -> security.login(login(BASE), KEY));
            ReflectionTestUtils.setField(security, "legacyLoginEnabled", true);
            rejected(HttpStatus.GONE, () -> security.login(login(BASE), KEY));
            ReflectionTestUtils.setField(
                    security, "legacyAuthoritySource", "legacy login unit fixture");
            assertNotNull(security.login(login(BASE), KEY));
        }
    }

    static MockServerHttpRequest login(String origin) {
        return MockServerHttpRequest.post(BASE + "/api/admin/console/login")
                .header("Origin", origin)
                .remoteAddress(new InetSocketAddress("127.0.0.1", 5000))
                .build();
    }

    static MockServerHttpRequest request(String raw, String csrf, String origin) {
        var request =
                MockServerHttpRequest.put(BASE + "/api/admin/console/agents/default")
                        .cookie(new HttpCookie(AdminSecurity.COOKIE, raw));
        if (csrf != null) request.header(AdminSecurity.CSRF_HEADER, csrf);
        if (origin != null) request.header("Origin", origin);
        return request.build();
    }

    static void rejected(HttpStatus status, Runnable action) {
        assertEquals(status, assertThrows(AdminSecurity.Rejected.class, action::run).status);
    }

    @Test
    void configuredPasswordReplacesBrowserKeyAndRevokesOldSessions() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var security = security(f, true, KEY, false, "");
            var old = security.login(login(BASE), KEY);
            security.configurePassword("fixture-password-2026");
            rejected(HttpStatus.UNAUTHORIZED, () -> security.login(login(BASE), KEY));
            rejected(
                    HttpStatus.UNAUTHORIZED,
                    () -> security.login(login(BASE), "incorrect-password"));
            rejected(
                    HttpStatus.UNAUTHORIZED,
                    () ->
                            security.authenticate(
                                    request(old.cookie().getValue(), null, null), false));
            var authenticated = security.login(login(BASE), "fixture-password-2026");
            assertEquals(
                    authenticated.session(),
                    security.authenticate(
                            request(authenticated.cookie().getValue(), null, null), false));
            assertThrows(IllegalArgumentException.class, () -> security.configurePassword("short"));
        }
    }

    @Test
    void cookieCredentialsAndCsrfArePersistedOnlyAsHashesAndSurviveServiceRestart() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var security = security(f, true, KEY, false, "");
            var login = security.login(login(BASE), KEY);
            String raw = login.cookie().getValue(), csrf = login.session().csrfToken();
            assertEquals(43, raw.length());
            assertNotEquals(raw, csrf);
            assertTrue(login.cookie().isHttpOnly());
            assertEquals("Strict", login.cookie().getSameSite());
            assertFalse(login.cookie().isSecure());
            assertEquals("/api/admin/console", login.cookie().getPath());
            assertEquals(1800, login.cookie().getMaxAge().toSeconds());
            var row = f.db.queryForMap("SELECT * FROM agent_admin_session");
            assertNotEquals(raw, row.get("session_hash"));
            assertNotEquals(csrf, row.get("csrf_hash"));
            assertFalse(row.toString().contains(KEY));
            assertFalse(row.toString().contains(raw));
            assertFalse(row.toString().contains(csrf));
            assertEquals(
                    login.session(),
                    security(f, true, KEY, false, "")
                            .authenticate(request(raw, null, null), false));
            assertEquals(login.session(), security.authenticate(request(raw, csrf, BASE), true));
            rejected(
                    HttpStatus.FORBIDDEN,
                    () -> security.authenticate(request(raw, null, BASE), true));
            rejected(
                    HttpStatus.FORBIDDEN,
                    () ->
                            security.authenticate(
                                    request(raw, csrf, "https://attacker.example"), true));
            rejected(
                    HttpStatus.FORBIDDEN,
                    () -> security.authenticate(request(raw, csrf, null), true));
            rejected(
                    HttpStatus.UNAUTHORIZED,
                    () -> security.authenticate(request("a".repeat(43), csrf, BASE), true));
            var expired = security.logout(request(raw, csrf, BASE));
            assertEquals(0, expired.getMaxAge().toSeconds());
            rejected(
                    HttpStatus.UNAUTHORIZED,
                    () -> security.authenticate(request(raw, null, null), false));
            assertEquals(
                    2,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_admin_audit", Integer.class));
        }
    }

    @Test
    void exactOriginAndExplicitSecureCookiePolicyApplyBeforeLogin() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            assertThrows(
                    IllegalArgumentException.class, () -> security(f, true, "short", false, ""));
            var disabled = security(f, false, "", true, "");
            rejected(HttpStatus.NOT_FOUND, () -> disabled.login(login(BASE), ""));
            var secure = security(f, true, KEY, true, "");
            assertFalse(secure.login(login(BASE), KEY).cookie().isSecure());
            var local = security(f, true, KEY, false, "");
            rejected(HttpStatus.FORBIDDEN, () -> local.login(login("null"), KEY));
            rejected(HttpStatus.FORBIDDEN, () -> local.login(login("http://127.0.0.1:18081"), KEY));
            var forwarded =
                    MockServerHttpRequest.post(BASE + "/api/admin/console/login")
                            .header("Origin", "https://attacker.example")
                            .header("X-Forwarded-Host", "attacker.example")
                            .header("X-Forwarded-Proto", "https")
                            .build();
            rejected(HttpStatus.FORBIDDEN, () -> local.login(forwarded, KEY));
            var proxy = security(f, true, KEY, true, "https://console.example");
            assertTrue(proxy.login(login("https://console.example"), KEY).cookie().isSecure());
            assertFalse(proxy.login(login(BASE), KEY).cookie().isSecure());
        }
    }

    @Test
    void explicitLocalAdminOriginsAllowLoginCsrfAndLogoutWithoutWeakeningPublicCookies() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var security = security(f, true, KEY, true, "https://console.example");
            security.configureLocalOrigins("http://localhost:18080,http://127.0.0.1:18080");
            var local =
                    MockServerHttpRequest.post("http://localhost:18080/api/admin/console/login")
                            .header("Origin", "http://localhost:18080")
                            .header("Sec-Fetch-Site", "same-origin")
                            .remoteAddress(new InetSocketAddress("127.0.0.1", 5000))
                            .build();
            var login = security.login(local, KEY);
            assertFalse(login.cookie().isSecure());
            assertTrue(login.cookie().isHttpOnly());
            var mutation =
                    MockServerHttpRequest.post("http://localhost:18080/api/admin/console/logout")
                            .header("Origin", "http://localhost:18080")
                            .header(AdminSecurity.CSRF_HEADER, login.session().csrfToken())
                            .cookie(new HttpCookie(AdminSecurity.COOKIE, login.cookie().getValue()))
                            .remoteAddress(new InetSocketAddress("::1", 5000))
                            .build();
            assertEquals(login.session(), security.authenticate(mutation, true));
            assertFalse(security.logout(mutation).isSecure());
            var publicLogin =
                    security.login(AdminConsoleSecurityTest.login("https://console.example"), KEY);
            assertTrue(publicLogin.cookie().isSecure());
            var foreign =
                    MockServerHttpRequest.post("http://localhost:18080/api/admin/console/login")
                            .header("Origin", "https://attacker.example")
                            .remoteAddress(new InetSocketAddress("203.0.113.1", 5000))
                            .header("X-Forwarded-For", "127.0.0.1")
                            .build();
            rejected(HttpStatus.FORBIDDEN, () -> security.login(foreign, KEY));
            var wrongPort =
                    MockServerHttpRequest.post("http://localhost:18081/api/admin/console/login")
                            .header("Origin", "http://localhost:18080")
                            .remoteAddress(new InetSocketAddress("127.0.0.1", 5000))
                            .build();
            rejected(HttpStatus.FORBIDDEN, () -> security.login(wrongPort, KEY));
            var wrongCsrf =
                    MockServerHttpRequest.post("http://localhost:18080/api/admin/console/agents")
                            .header("Origin", "http://localhost:18080")
                            .cookie(
                                    new HttpCookie(
                                            AdminSecurity.COOKIE, publicLogin.cookie().getValue()))
                            .remoteAddress(new InetSocketAddress("127.0.0.1", 5000))
                            .build();
            rejected(HttpStatus.FORBIDDEN, () -> security.authenticate(wrongCsrf, true));
        }
    }

    @Test
    void absoluteExpiryKeyRotationAndLoginRateLimitAreEnforced() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var security = security(f, true, KEY, false, "");
            var first = security.login(login(BASE), KEY);
            String raw = first.cookie().getValue();
            rejected(
                    HttpStatus.UNAUTHORIZED,
                    () ->
                            security(f, true, KEY + "rotated", false, "")
                                    .authenticate(request(raw, null, null), false));
            f.db.update("UPDATE agent_admin_session SET expires_at=0");
            rejected(
                    HttpStatus.UNAUTHORIZED,
                    () -> security.authenticate(request(raw, null, null), false));
            var throttled = security(f, true, KEY, false, "");
            for (int i = 0; i < 10; i++)
                rejected(HttpStatus.UNAUTHORIZED, () -> throttled.login(login(BASE), "incorrect"));
            rejected(HttpStatus.TOO_MANY_REQUESTS, () -> throttled.login(login(BASE), KEY));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='admin_login'",
                            Integer.class));
        }
    }
}
