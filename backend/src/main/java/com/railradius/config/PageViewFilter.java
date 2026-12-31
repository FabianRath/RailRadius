package com.railradius.config;

import com.railradius.service.UsageCounts;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * Counts each load of a page of the site (the map page and {@link WebConfig}'s others) into {@link UsageCounts}, as
 * one number, and nothing about the visitor. A 304 counts too: the page is served with no-cache, so every reload asks
 * the server, and a reload the browser answers from its cache is still a view.
 */
@Component
@RequiredArgsConstructor
public class PageViewFilter extends OncePerRequestFilter {

    private static final Set<String> MAP_PAGE_PATHS = Set.of("/", "/index.html");
    private static final int FIRST_ERROR_STATUS = 400;

    private final UsageCounts usageCounts;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        chain.doFilter(request, response);
        String path = request.getRequestURI();
        if ("GET".equals(request.getMethod())
                && (MAP_PAGE_PATHS.contains(path) || WebConfig.PAGE_PATHS.contains(path))
                && response.getStatus() < FIRST_ERROR_STATUS) {
            usageCounts.countPageView();
        }
    }
}
