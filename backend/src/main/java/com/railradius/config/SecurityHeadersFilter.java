package com.railradius.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * Adds the browser security headers to every response that reaches it, static files and API alike;
 * {@link HostCheckFilter} runs before it, so its refusals carry none. HSTS is left to the TLS proxy.
 */
@Component
public class SecurityHeadersFilter extends OncePerRequestFilter {

    private static final String MAP_HOST = "https://tiles.openfreemap.org";

    // Images: data: for MapLibre's control icons in its CSS, blob: for the sprite and raster tiles it decodes.
    // MapLibre starts its worker from the same-origin worker file, so 'self' suffices for workers.
    private static final String CONTENT_SECURITY_POLICY = policy("script-src 'self'");
    // The browser engine's worker (#12) and its helpers take the CSP of their own script. They run the engine's
    // WebAssembly, so only there may scripts compile it; no script may eval (#273)
    private static final Set<String> ENGINE_WORKER_PATHS = Set.of("/js/engine-worker.js", "/engine/thread-worker.js");
    private static final String ENGINE_WORKER_POLICY = policy("script-src 'self' 'wasm-unsafe-eval'");
    private static final String NOSNIFF = "nosniff";
    private static final String FRAME_OPTIONS = "DENY";
    // Same-origin calls need no referrer, and OpenFreeMap needs none, so no page URL leaves the site
    private static final String REFERRER_POLICY = "no-referrer";
    // No other site may load our files or keep a handle on our window (GHSA-3vrx-845j-5xjp); the page needs neither
    private static final String SAME_ORIGIN = "same-origin";
    // With the opener policy it isolates the page from others, which browsers ask for before threads may share memory,
    // as the browser engine's do. Whatever the page loads from elsewhere has to agree: OpenFreeMap's CORS header does.
    // A worker's script needs it too, also one from the browser's cache (WebConfig, VENDOR_PATH)
    private static final String REQUIRE_CORP = "require-corp";
    // The page uses no device feature, so none may be asked for, also not by a script that got in somehow
    private static final String PERMISSIONS_POLICY = "camera=(), microphone=(), geolocation=(), payment=(), usb=(), "
            + "bluetooth=(), serial=(), hid=(), midi=(), display-capture=(), interest-cohort=()";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Content-Security-Policy", ENGINE_WORKER_PATHS.contains(request.getRequestURI())
                ? ENGINE_WORKER_POLICY : CONTENT_SECURITY_POLICY);
        response.setHeader("X-Content-Type-Options", NOSNIFF);
        response.setHeader("X-Frame-Options", FRAME_OPTIONS);
        response.setHeader("Referrer-Policy", REFERRER_POLICY);
        response.setHeader("Cross-Origin-Resource-Policy", SAME_ORIGIN);
        response.setHeader("Cross-Origin-Opener-Policy", SAME_ORIGIN);
        response.setHeader("Cross-Origin-Embedder-Policy", REQUIRE_CORP);
        response.setHeader("Permissions-Policy", PERMISSIONS_POLICY);
        chain.doFilter(request, response);
    }

    private static String policy(String scriptSources) {
        return String.join("; ",
                "default-src 'self'",
                scriptSources,
                "connect-src 'self' " + MAP_HOST,
                "img-src 'self' data: blob: " + MAP_HOST,
                "worker-src 'self'",
                "object-src 'none'",
                "base-uri 'self'",
                "form-action 'self'",
                "frame-ancestors 'none'");
    }
}
