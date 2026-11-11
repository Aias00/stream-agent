package org.streamagent.gateway.security;

import org.springframework.core.io.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;

@RestController
@EnabledRole("gateway")
public class InvitationPageController {
    @GetMapping("/invite.html")
    public ResponseEntity<Resource> page() {
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .header("X-Frame-Options", "DENY")
                .header("X-Content-Type-Options", "nosniff")
                .header(
                        "Content-Security-Policy",
                        "default-src 'none'; script-src 'self'; style-src 'self'; connect-src"
                                + " 'self'; frame-ancestors 'none'; base-uri 'none'; form-action"
                                + " 'self'")
                .body(new ClassPathResource("static/invite.html"));
    }
}
