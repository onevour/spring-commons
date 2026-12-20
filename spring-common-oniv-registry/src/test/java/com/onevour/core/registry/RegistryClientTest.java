package com.onevour.core.registry;

import com.onevour.core.registry.model.RegistryPage;
import com.onevour.core.registry.model.RegistryDatabase;
import com.onevour.core.registry.model.RegistryTenant;
import com.onevour.core.registry.model.RegistryTenantRequest;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class RegistryClientTest {

    private static final String TENANT_JSON = "{\"code\":200,\"message\":\"success\",\"result\":{"
            + "\"application_code\":\"SALESMAN\",\"tenant_key\":\"99-JKT003\",\"db_mode\":\"SHARED\",\"status\":\"ACTIVE\","
            + "\"attributes\":{\"modules\":[\"SALES\"]},\"modified_date\":1797342849646,\"unknown_field\":1,"
            + "\"database\":{\"db_key\":\"shared1\",\"database_name\":\"sds_mobile_shared\",\"node\":{\"node_key\":\"n1\","
            + "\"engine\":\"mariadb\",\"host\":\"mariadb-sds\",\"port\":3306,\"tier\":\"SHARED\",\"active\":true}}}}";

    private HttpServer server;

    private final List<String> requests = new ArrayList<>();

    private final List<String> bodies = new ArrayList<>();

    private int status = 200;

    private String response = TENANT_JSON;

    private RegistryClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        RegistryProperties properties = new RegistryProperties();
        properties.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        properties.setKey("test-key");
        properties.setApplication("SALESMAN");
        client = new RegistryClient(properties);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String key = exchange.getRequestHeaders().getFirst(RegistryClient.KEY_HEADER);
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " key=" + key);
        bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add(RegistryClient.TRACE_HEADER, "trace-1");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    void shouldReadTenantWithDatabaseWhenRegistryAnswers200() {
        // Act
        Optional<RegistryTenant> tenant = client.tenant("99-JKT003");

        // Assert
        assertThat(requests).containsExactly("GET /internal/applications/SALESMAN/tenants/99-JKT003 key=test-key");
        assertThat(tenant).isPresent();
        assertThat(tenant.get().getDatabase().jdbcUrl()).isEqualTo("jdbc:mariadb://mariadb-sds:3306/sds_mobile_shared");
        assertThat(tenant.get().getAttributes()).containsKey("modules");
        assertThat(tenant.get().getModifiedDate()).isEqualTo(1797342849646L);
    }

    @Test
    void shouldReadMainDatabaseWhenRegistryMarkedOne() {
        // Arrange
        response = "{\"code\":200,\"message\":\"success\",\"result\":{\"db_key\":\"sds_mobile\",\"database_name\":\"sds_mobile\","
                + "\"main\":true,\"node\":{\"node_key\":\"mariadb-sds\",\"engine\":\"mariadb\",\"host\":\"mariadb-sds\",\"port\":3306,\"tier\":\"SHARED\"}}}";

        // Act
        Optional<RegistryDatabase> main = client.mainDatabase();

        // Assert
        assertThat(requests).containsExactly("GET /internal/applications/SALESMAN/databases?main=true key=test-key");
        assertThat(main).isPresent();
        assertThat(main.get().isMain()).isTrue();
        assertThat(main.get().jdbcUrl()).isEqualTo("jdbc:mariadb://mariadb-sds:3306/sds_mobile");
    }

    @Test
    void shouldReturnEmptyWhenTenantNotFound() {
        // Arrange
        status = 404;
        response = "{\"code\":404,\"message\":\"tenant tidak ada\",\"errors\":{\"code\":\"NOT_FOUND\"}}";

        // Act
        Optional<RegistryTenant> tenant = client.tenant("NOPE");

        // Assert
        assertThat(tenant).isEmpty();
    }

    @Test
    void shouldThrowWithErrorCodeAndTraceWhenRegistryRejects() {
        // Arrange
        status = 409;
        response = "{\"code\":409,\"message\":\"db_key dipakai\",\"errors\":{\"code\":\"DUPLICATE_DATA\"}}";

        // Act
        Throwable thrown = catchThrowable(() -> client.saveTenant("99-JKT003", new RegistryTenantRequest()));

        // Assert
        assertThat(thrown).isInstanceOf(RegistryException.class).hasMessage("db_key dipakai");
        RegistryException error = (RegistryException) thrown;
        assertThat(error.isConflict()).isTrue();
        assertThat(error.getErrorCode()).isEqualTo("DUPLICATE_DATA");
        assertThat(error.getTraceId()).isEqualTo("trace-1");
    }

    @Test
    void shouldSendSnakeCaseBodyWhenSavingTenant() {
        // Arrange
        RegistryTenantRequest request = new RegistryTenantRequest();
        request.setDbKey("shared1");
        request.setDbMode("SHARED");

        // Act
        client.saveTenant("99-JKT003", request);

        // Assert
        assertThat(requests.get(0)).startsWith("PUT /internal/applications/SALESMAN/tenants/99-JKT003");
        assertThat(bodies.get(0)).contains("\"db_key\":\"shared1\"").contains("\"db_mode\":\"SHARED\"");
    }

    @Test
    void shouldAskDeltaSortedByKeyWhenModifiedFromGiven() {
        // Arrange
        response = "{\"code\":200,\"result\":{\"values\":[],\"page\":0,\"last\":true,\"empty\":true}}";

        // Act
        RegistryPage<RegistryTenant> page = client.tenantPage(0, 200, 1000L);

        // Assert
        assertThat(requests.get(0)).startsWith("GET /internal/applications/SALESMAN/tenants/page"
                + "?page=0&size=200&sort=tenant_key,asc&modified_date_from=1000");
        assertThat(page.isLast()).isTrue();
    }

    @Test
    void shouldThrowUnavailableWhenRegistryDown() {
        // Arrange
        server.stop(0);

        // Act
        Throwable thrown = catchThrowable(() -> client.tenant("99-JKT003"));

        // Assert
        assertThat(thrown).isInstanceOf(RegistryException.class);
        assertThat(((RegistryException) thrown).isUnavailable()).isTrue();
    }

    @Test
    void shouldEncodePathSegmentWhenKeyHasSpace() {
        // Act
        client.tenantByLoginCode("pt maju");

        // Assert
        assertThat(requests.get(0)).startsWith("GET /internal/applications/SALESMAN/tenants/login-code/pt%20maju");
    }

    @Test
    void shouldFailFastWhenKeyMissing() {
        // Arrange
        RegistryProperties properties = new RegistryProperties();
        properties.setUrl("http://localhost:1");
        properties.setApplication("SALESMAN");

        // Act
        Throwable thrown = catchThrowable(() -> new RegistryClient(properties));

        // Assert
        assertThat(thrown).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void shouldCarrySiteAttributesWhenReadingAndSavingSites() {
        // Arrange: langganan per site, site punya modul dan limit sendiri
        response = "{\"code\":200,\"message\":\"success\",\"result\":[{\"oniv_tenant_id\":\"01S\",\"site_id\":\"S001\","
                + "\"site_code\":\"S001\",\"main\":false,\"status\":\"ACTIVE\","
                + "\"attributes\":{\"modules\":[\"HR_PAYROLL\"],\"limits\":{\"max_users\":10}}}]}";

        // Act
        List<com.onevour.core.registry.model.RegistrySite> sites = client.sites("4");
        com.onevour.core.registry.model.RegistrySiteRequest request = new com.onevour.core.registry.model.RegistrySiteRequest();
        request.setOnivTenantId("01S");
        request.setAttributes(java.util.Map.of("modules", List.of("HR_PAYROLL")));
        response = "{\"code\":200,\"message\":\"success\",\"result\":{\"oniv_tenant_id\":\"01S\",\"site_id\":\"S001\"}}";
        client.saveSite("4", "S001", request);

        // Assert
        assertThat(sites).hasSize(1);
        assertThat(sites.get(0).getAttributes()).containsEntry("modules", List.of("HR_PAYROLL"));
        assertThat(bodies.get(1)).contains("\"attributes\":{\"modules\":[\"HR_PAYROLL\"]}");
    }
}
