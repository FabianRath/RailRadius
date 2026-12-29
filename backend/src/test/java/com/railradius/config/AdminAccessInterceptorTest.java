package com.railradius.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AdminAccessInterceptorTest {

    private static final String CLIENT_IP = "203.0.113.7";

    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void allowedCallIsLetThrough() throws Exception {
        assertThat(interceptor("secret").preHandle(requestWithToken("secret"), response, null)).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void wrongTokenIsUnauthorized() throws Exception {
        assertThat(interceptor("secret").preHandle(requestWithToken("guess"), response, null)).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void unconfiguredTokenIsForbidden() throws Exception {
        assertThat(interceptor("").preHandle(requestWithToken(""), response, null)).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
    }

    @Test
    void throttledClientIsTooManyRequests() throws Exception {
        AdminAccessInterceptor interceptor = interceptor("secret");
        for (int i = 0; i < 5; i++) {
            interceptor.preHandle(requestWithToken("guess"), new MockHttpServletResponse(), null);
        }

        assertThat(interceptor.preHandle(requestWithToken("secret"), response, null)).isFalse();
        assertThat(response.getStatus()).isEqualTo(429);
    }

    @Test
    void everyAdminPathIsGuarded() {
        class Registry extends InterceptorRegistry {
            List<Object> registered() {
                return getInterceptors();
            }
        }
        AdminAccessInterceptor interceptor = interceptor("secret");
        Registry registry = new Registry();

        new WebConfig(interceptor).addInterceptors(registry);

        assertThat(registry.registered()).singleElement().isInstanceOfSatisfying(MappedInterceptor.class, mapped -> {
            assertThat(mapped.getInterceptor()).isSameAs(interceptor);
            assertThat(mapped.getIncludePathPatterns()).containsExactly("/api/admin/**");
        });
    }

    private static AdminAccessInterceptor interceptor(String token) {
        return new AdminAccessInterceptor(new AdminAccess(token, new AdminSessions(), new AdminLoginThrottle()));
    }

    private static MockHttpServletRequest requestWithToken(String token) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/admin/gtfs-stats");
        request.addHeader(AdminAccess.HEADER, token);
        request.setRemoteAddr(CLIENT_IP);
        return request;
    }
}
