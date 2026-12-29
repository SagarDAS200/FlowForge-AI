package com.flowforge;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Defense in depth for the public demo deployment. The API has no published host port.
 * The reverse proxy overwrites the client address header; never trust arbitrary X-Forwarded-For.
 */
@Component
@ConditionalOnProperty(name = "flowforge.cloud-enabled", havingValue = "true")
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
class CloudSafety extends OncePerRequestFilter {
    static final int MAX_BODY = 256 * 1024;
    private static final long WINDOW_NS = 10_000_000_000L;
    private static final int GLOBAL_LIMIT = 240, CLIENT_LIMIT = 40;
    private static final int MAX_CLIENTS = 1024;
    private final Map<String,Integer> requests = new HashMap<>();
    private long windowStart = System.nanoTime();
    private int total;

    @Bean @Order(Ordered.HIGHEST_PRECEDENCE) ApplicationRunner validateCloudConfiguration(Environment env) {
        return args -> {
            if (!env.getProperty("flowforge.demo-enabled", Boolean.class, false))
                throw new IllegalStateException("Cloud mode requires the public synthetic demo");
            if (!env.getProperty("flowforge.bootstrap-key", "").isBlank())
                throw new IllegalStateException("Cloud demo mode does not accept an administrator API key");
            String db = env.getProperty("spring.datasource.password", "");
            String mq = env.getProperty("spring.rabbitmq.password", "");
            if (db.length() < 24 || mq.length() < 24 || db.equals(mq))
                throw new IllegalStateException("Cloud mode requires distinct database and broker passwords of at least 24 characters");
        };
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        return !(path.equals("/api") || path.startsWith("/api/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        // Only Caddy can reach the API in the cloud topology; it sets this from the TCP peer.
        // If no proxy header is available (e.g., a loopback test), use the remote address.
        String ip = request.getHeader("X-FlowForge-Client-IP");
        if (ip == null || !ip.matches("[0-9a-fA-F:.]{1,64}")) ip = request.getRemoteAddr();
        if (!admit(ip)) {
            response.setHeader("Retry-After", "10");
            error(response, 429, "Request rate limit reached; try again shortly");
            return;
        }
        boolean publicStatus = "/api/demo/status".equals(request.getServletPath())
            && ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()));
        if (!publicStatus && !DemoWorkspace.MARKER.equals(request.getHeader("X-API-Key"))) {
            error(response, 401, "Public cloud demo accepts only the demo access marker");
            return;
        }
        if (request.getContentLengthLong() > MAX_BODY) {
            error(response, 413, "Request body exceeds 256 KiB");
            return;
        }
        if ("POST".equals(request.getMethod()) || "PUT".equals(request.getMethod()) || "PATCH".equals(request.getMethod())) {
            // Enforce the same bound for chunked bodies, before JSON parsing.
            byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
            if (body.length > MAX_BODY) {
                error(response, 413, "Request body exceeds 256 KiB");
                return;
            }
            chain.doFilter(new BodyRequest(request, body), response);
        } else {
            chain.doFilter(request, response);
        }
    }

    private synchronized boolean admit(String ip) {
        long now = System.nanoTime();
        if (now - windowStart >= WINDOW_NS) {
            requests.clear();
            total = 0;
            windowStart = now;
        }
        if (total >= GLOBAL_LIMIT || (!requests.containsKey(ip) && requests.size() >= MAX_CLIENTS))
            return false;
        int count = requests.getOrDefault(ip, 0);
        if (count >= CLIENT_LIMIT) return false;
        requests.put(ip, count+1);
        total++;
        return true;
    }

    private static void error(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        // Only fixed server-side messages are passed here.
        response.getWriter().write("{\"error\":\""+message+"\"}");
    }

    private static class BodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;
        BodyRequest(HttpServletRequest request, byte[] body) { super(request); this.body=body; }
        @Override public int getContentLength() { return body.length; }
        @Override public long getContentLengthLong() { return body.length; }
        @Override public ServletInputStream getInputStream() {
            ByteArrayInputStream bytes = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return bytes.read(); }
                @Override public int read(byte[] b, int off, int len) { return bytes.read(b,off,len); }
                @Override public boolean isFinished() { return bytes.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("Synchronous API only");
                }
            };
        }
        @Override public BufferedReader getReader() throws IOException {
            String encoding = getCharacterEncoding();
            return new BufferedReader(new InputStreamReader(getInputStream(), encoding == null ? "UTF-8" : encoding));
        }
    }
}
