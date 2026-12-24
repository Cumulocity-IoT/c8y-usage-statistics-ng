package com.cumulocity.metrics.aggregator.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.cumulocity.metrics.aggregator.model.device.DeviceStatisticsAggregation;
import com.cumulocity.metrics.aggregator.model.microservice.MicroservicesStatisticsAggregation;
import com.cumulocity.metrics.aggregator.model.microservice.TenantStatisticsAggregation;
import com.cumulocity.metrics.aggregator.service.DeviceMetricsAggregationService;
import com.cumulocity.metrics.aggregator.service.MicroservicesMetricsAggregationService;
import com.cumulocity.metrics.aggregator.service.TenantMetricsAggregationService;
import com.cumulocity.microservice.context.credentials.MicroserviceCredentials;
import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Sends real HTTP requests through Tomcat and the Cumulocity security filters,
 * with a local stand-in for the platform's user API. Dependency updates (Tomcat,
 * Spring Security, Spring MVC, Jackson) are merged without a manual review, so
 * this has to catch an endpoint that stops answering or stops being protected.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@ActiveProfiles("prod")
class HttpSecurityTest {

	private static final String TENANTS = "/tenants/?dateFrom=2026-01-01&dateTo=2026-01-31";
	private static final String MICROSERVICES = "/microservices/?dateFrom=2026-01-01&dateTo=2026-01-31";
	private static final String PRODUCT_SERVICES = "/microservices/productServices";
	private static final String DEVICES = "/devices/monthly/2026-01-01";
	private static final String DAILY = "/devices/dailystatistics";

	private static final HttpServer PLATFORM = startPlatform();

	@Value("${local.server.port}")
	int port;

	/** Would look up the microservice's own registration on the platform. */
	@MockitoBean
	MicroserviceSubscriptionsService subscriptions;
	@MockitoBean
	DeviceMetricsAggregationService deviceService;
	@MockitoBean
	MicroservicesMetricsAggregationService microservicesService;
	@MockitoBean
	TenantMetricsAggregationService tenantService;

	@DynamicPropertySource
	static void platform(DynamicPropertyRegistry registry) {
		registry.add("C8Y.baseURL", () -> "http://localhost:" + PLATFORM.getAddress().getPort());
	}

	@AfterAll
	static void stopPlatform() {
		PLATFORM.stop(0);
	}

	@BeforeEach
	void stubServices() {
		when(subscriptions.getCredentials("t100")).thenReturn(Optional.of(MicroserviceCredentials.builder()
				.tenant("t100").username("service_metrics-aggregator").password("secret").build()));
		when(deviceService.getAggregatedDeviceClassStatistics(eq("monthly"), any(), anyBoolean()))
				.thenReturn(new DeviceStatisticsAggregation());
		when(deviceService.getDailyStatistics(anyBoolean())).thenReturn(new DeviceStatisticsAggregation());
		when(microservicesService.getMicroservicesStatisticsOverview(any(), any()))
				.thenReturn(new MicroservicesStatisticsAggregation());
		when(microservicesService.getProductServices()).thenReturn(List.of("smartrule"));
		when(tenantService.getTenantStatisticsOverview(any(), any())).thenReturn(new TenantStatisticsAggregation());
	}

	@Test
	void healthIsPublic() throws Exception {
		assertEquals(200, get("/health", null).statusCode());
	}

	@ParameterizedTest
	@ValueSource(strings = { TENANTS, MICROSERVICES, PRODUCT_SERVICES, DEVICES, DAILY })
	void rejectsAnonymous(String path) throws Exception {
		assertEquals(401, get(path, null).statusCode());
	}

	@ParameterizedTest
	@ValueSource(strings = { TENANTS, MICROSERVICES, PRODUCT_SERVICES, DEVICES, DAILY })
	void rejectsWrongPassword(String path) throws Exception {
		assertEquals(401, get(path, "unknown").statusCode());
	}

	@ParameterizedTest
	@ValueSource(strings = { TENANTS, MICROSERVICES, PRODUCT_SERVICES, DEVICES, DAILY })
	void rejectsUserWithOnlyOneOfTheTwoRoles(String path) throws Exception {
		assertEquals(403, get(path, "limited").statusCode());
	}

	@ParameterizedTest
	@ValueSource(strings = { TENANTS, MICROSERVICES, PRODUCT_SERVICES, DEVICES, DAILY })
	void answersAuthorizedUserWithJson(String path) throws Exception {
		HttpResponse<String> response = get(path, "admin");
		assertEquals(200, response.statusCode(), response.body());
		assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
	}

	@Test
	void returnsTheServiceResult() throws Exception {
		assertEquals("[\"smartrule\"]", get(PRODUCT_SERVICES, "admin").body());
	}

	@Test
	void rejectsInvalidDate() throws Exception {
		assertEquals(400, get("/devices/monthly/not-a-date", "admin").statusCode());
	}

	private HttpResponse<String> get(String path, String user) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
		if (user != null) {
			request.header("Authorization", "Basic " + Base64.getEncoder()
					.encodeToString(("t100/" + user + ":secret").getBytes(StandardCharsets.UTF_8)));
		}
		return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static HttpServer startPlatform() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
			server.createContext("/", HttpSecurityTest::answer);
			server.start();
			return server;
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	private static void answer(HttpExchange exchange) throws IOException {
		String header = exchange.getRequestHeaders().getFirst("Authorization");
		String user = header == null || !header.startsWith("Basic ") ? ""
				: new String(Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8)
						.replaceAll("^.*/|:.*$", "");
		String roles = switch (user) {
			case "admin" -> "{\"id\":\"ROLE_TENANT_STATISTICS_READ\",\"name\":\"ROLE_TENANT_STATISTICS_READ\"},{\"id\":\"ROLE_TENANT_MANAGEMENT_READ\",\"name\":\"ROLE_TENANT_MANAGEMENT_READ\"}";
			case "limited" -> "{\"id\":\"ROLE_TENANT_STATISTICS_READ\",\"name\":\"ROLE_TENANT_STATISTICS_READ\"}";
			default -> null;
		};
		String path = exchange.getRequestURI().getPath();
		String base = "http://localhost:" + PLATFORM.getAddress().getPort();
		int status = 200;
		String body;
		if (roles == null) {
			status = 401;
			body = "{\"error\":\"security/Unauthorized\",\"message\":\"Invalid credentials\"}";
		} else if (path.equals("/platform")) {
			body = "{\"self\":\"" + base + "/platform\",\"user\":{\"self\":\"" + base + "/user\",\"currentUser\":\"" + base
					+ "/user/currentUser\"}}";
		} else if (path.equals("/user/currentUser")) {
			body = "{\"id\":\"" + user + "\",\"userName\":\"" + user + "\",\"effectiveRoles\":[" + roles + "]}";
		} else {
			status = 404;
			body = "{\"error\":\"general/Not Found\",\"message\":\"" + path + "\"}";
		}
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type",
				status == 200 ? exchange.getRequestHeaders().getFirst("Accept") : "application/json");
		exchange.sendResponseHeaders(status, bytes.length);
		exchange.getResponseBody().write(bytes);
		exchange.close();
	}
}
