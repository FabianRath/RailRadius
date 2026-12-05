package com.railradius.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Answers 421 to a request whose Host is neither a loopback name nor one of {@code railradius.allowed-hosts}. Against
 * DNS rebinding (GHSA-rfx9-3m5v-q8pp): a page that points its own name at 127.0.0.1 reaches the app through the
 * admin's SSH tunnel as same-origin, past the proxy, and could set X-Forwarded-For, which the app trusts from
 * loopback, to step around the per-client limits. Such a request still carries the page's own name as Host.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class HostCheckFilter extends OncePerRequestFilter {

    // Not in HttpServletResponse
    static final int MISDIRECTED_REQUEST = 421;
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

    private final Set<String> allowedHosts;

    public HostCheckFilter(@Value("${railradius.allowed-hosts:}") String allowedHosts) {
        this.allowedHosts = Stream.concat(LOOPBACK_HOSTS.stream(), Arrays.stream(allowedHosts.split(",")))
                .map(host -> host.strip().toLowerCase(Locale.ROOT))
                .filter(host -> !host.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!allowedHosts.contains(request.getServerName().toLowerCase(Locale.ROOT))) {
            response.sendError(MISDIRECTED_REQUEST);
            return;
        }
        chain.doFilter(request, response);
    }
}
