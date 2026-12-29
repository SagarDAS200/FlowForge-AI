package com.flowforge;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;

/**
 * Render terminates public HTTPS. Apply the Compose edge's path and header policy
 * inside the application without adding a third process. Do not trust a public
 * request to supply the private Caddy client identity header.
 */
@Component
@ConditionalOnProperty(name = "flowforge.render-enabled", havingValue = "true")
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class RenderEdge extends OncePerRequestFilter {
    private static final Set<String> STATIC = Set.of("/", "/index.html", "/app.js", "/styles.css", "/favicon.ico");
    private static final String CLIENT_HEADER = "X-FlowForge-Client-IP";
    private final DemoWorkspace demo;
    RenderEdge(DemoWorkspace demo) { this.demo = demo; }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");
        response.setHeader("Strict-Transport-Security", "max-age=31536000");
        String path = request.getServletPath();
        // Static readiness only: no DB query or revealing actuator details.
        if ("/healthz".equals(path) && ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))) {
            response.setStatus(demo.available() ? 200 : 503);
            response.setHeader("Cache-Control", "no-store");
            return;
        }
        if (!STATIC.contains(path) && !path.startsWith("/api/")) {
            response.setStatus(404);
            return;
        }
        // CloudSafety rate limits using the TCP peer when the private header is absent.
        // A platform proxy might share that peer among all reviewers: fail conservatively.
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override public String getHeader(String name) {
                return CLIENT_HEADER.equalsIgnoreCase(name) ? null : super.getHeader(name);
            }
            @Override public Enumeration<String> getHeaders(String name) {
                return CLIENT_HEADER.equalsIgnoreCase(name) ? Collections.emptyEnumeration() : super.getHeaders(name);
            }
            @Override public Enumeration<String> getHeaderNames() {
                List<String> names = Collections.list(super.getHeaderNames());
                names.removeIf(CLIENT_HEADER::equalsIgnoreCase);
                return Collections.enumeration(names);
            }
        }, response);
    }
}
