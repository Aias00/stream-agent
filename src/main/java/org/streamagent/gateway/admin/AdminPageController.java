package org.streamagent.gateway.admin;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Separate SPA entry; mounting the console never acquires the chat writer lease. */
@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class AdminPageController {
    @GetMapping(
            value = {
                "/admin",
                "/admin/",
                "/settings/mail",
                "/settings/mail/",
                "/business/reviews",
                "/business/reviews/",
                "/reviews",
                "/reviews/"
            },
            produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<Resource> page() {
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .header("X-Frame-Options", "DENY")
                .header(
                        "Content-Security-Policy",
                        "frame-ancestors 'none'; base-uri 'self'; object-src 'none'")
                .body(new ClassPathResource("static/index.html"));
    }
}
