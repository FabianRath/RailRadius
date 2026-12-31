package com.railradius.config;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.EncodedResourceResolver;

import java.time.Duration;
import java.util.List;

@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    // Browsers keep these files for a year without asking again, and with them the headers they came with. So a new vN
    // is due when a file changes, and also when a header does that they are checked for (SecurityHeadersFilter): the
    // map's worker kept from before the embedder policy is refused, and the page then shows nothing
    private static final String VENDOR_PATH = "vendor/v2/";
    // The pages besides the search's "/", which are all the one index.html: js/pages.js tells them apart (#466)
    static final List<String> PAGE_PATHS = List.of("/landscape", "/graph");

    private final AdminAccessInterceptor adminAccessInterceptor;
    @Value("${spring.web.resources.static-locations:file:../frontend/}")
    private String[] staticLocations;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Matched like the controller mappings, so no path spelling can reach an admin handler unchecked
        registry.addInterceptor(adminAccessInterceptor).addPathPatterns("/api/admin/**");
    }

    // Forwarded as the welcome page is, so it gets the same headers and caching; "/graph/" stays a 404, as the page's
    // relative addresses would break there
    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        PAGE_PATHS.forEach(path -> registry.addViewController(path).setViewName("forward:/index.html"));
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String[] vendorLocations = new String[staticLocations.length];
        for (int i = 0; i < staticLocations.length; i++) {
            String location = staticLocations[i];
            vendorLocations[i] = location.endsWith("/") ? location + VENDOR_PATH : location + "/" + VENDOR_PATH;
        }
        registry.addResourceHandler("/" + VENDOR_PATH + "**")
                .addResourceLocations(vendorLocations)
                .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable())
                // A file's .br neighbour, as spring.web.resources.chain has it for the page's other files
                .resourceChain(false)
                .addResolver(new EncodedResourceResolver());
    }
}
