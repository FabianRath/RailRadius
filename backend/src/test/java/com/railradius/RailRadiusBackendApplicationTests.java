package com.railradius;

import com.railradius.controller.RailRadiusController;
import com.railradius.service.ReachabilityWarmer;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.endpoint.web.PathMappedEndpoints;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

// The environment of the other Spring tests, so that they all share one context
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class RailRadiusBackendApplicationTests {

	@Autowired
	ReachabilityWarmer warmer;

	@Autowired
	PathMappedEndpoints actuatorEndpoints;

	@Autowired
	RailRadiusController controller;

	@Autowired
	MeterRegistry meters;

	@Test
	void warmingIsCalledThroughTheAsyncProxy() {
		// B7: @Async only takes effect when the call goes through Spring's proxy, not from inside the same bean
		assertThat(AopUtils.isAopProxy(warmer)).isTrue();
	}

	// #2: the test profile loads no data, so health is DOWN; an uptime check on the status code alone must notice
	@Test
	void healthAnswers503WhileNoDataIsLoaded() {
		var health = controller.health();

		assertThat(health.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(health.getBody()).containsEntry("status", "DOWN");
	}

	@Test
	void onlyTheHealthAndMetricsActuatorEndpointsAreExposedOverHttp() {
		assertThat(actuatorEndpoints.getAllPaths()).containsExactlyInAnyOrder("/actuator/health", "/actuator/metrics");
	}

	@Test
	void theAppsMetersAndTheJvmsAreRegistered() {
		assertThat(meters.find("railradius.search.gate.running").gauge()).isNotNull();
		assertThat(meters.find("railradius.cache.entries").gauge()).isNotNull();
		assertThat(meters.find("jvm.memory.used").gauges()).isNotEmpty();
	}

}
