package com.railradius.config;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.time.Duration;

@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final AdminAccessInterceptor adminAccessInterceptor;
    @Value("${spring.web.resources.static-locations:file:../frontend/}")
    private String[] staticLocations;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // Matched like the controller mappings, so no path spelling can reach an admin handler unchecked
        registry.addInterceptor(adminAccessInterceptor).addPathPatterns("/api/admin/**");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String[] vendorLocations = new String[staticLocations.length];
        for (int i = 0; i < staticLocations.length; i++) {
            String location = staticLocations[i];
            vendorLocations[i] = location.endsWith("/") ? location + "vendor/v1/" : location + "/vendor/v1/";
        }
        registry.addResourceHandler("/vendor/v1/**")
                .addResourceLocations(vendorLocations)
                .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
    }
}
