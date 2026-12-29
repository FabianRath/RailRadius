package com.railradius.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Answers 403 to an API request another site's page made a browser send (GHSA-3vrx-845j-5xjp). CORS only keeps the
 * answer from that page; without this an image or a no-cors fetch on any page would make each of its visitors run a
 * search on this server, charged to the visitor. Current browsers send {@code Sec-Fetch-Site} on every request; curl,
 * the uptime check and older browsers send none and pass.
 */
@Component
public class CrossSiteApiFilter extends OncePerRequestFilter {

    private static final String API_PREFIX = "/api/";
    private static final String SEC_FETCH_SITE = "Sec-Fetch-Site";
    private static final String CROSS_SITE = "cross-site";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // The path as the handlers are matched by
        if (request.getServletPath().startsWith(API_PREFIX)
                && CROSS_SITE.equalsIgnoreCase(request.getHeader(SEC_FETCH_SITE))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        chain.doFilter(request, response);
    }
}
