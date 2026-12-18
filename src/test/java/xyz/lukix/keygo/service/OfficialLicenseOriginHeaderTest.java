package xyz.lukix.keygo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xyz.lukix.keygo.common.OfficialCheckStatus;
import xyz.lukix.keygo.entity.ActivationCode;
import xyz.lukix.keygo.repository.ActivationCodeRepository;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 缺陷回归：默认 JVM 参数下官方接口请求必须真实发出 {@code Origin} / {@code X-Lic-Client} / {@code Cookie} 头。
 * <p>
 * 用本地 {@link HttpServer} 作为官方接口桩，按官方口径校验请求头：缺少 {@code Origin}
 * （或 {@code X-Lic-Client}）时返回 403/40301「当前访问方式不受支持」。
 * 测试通过生产构造函数构建服务（走 {@code buildRestClient}），不依赖外网，也不设置任何 JVM 系统属性：
 * <ul>
 *   <li>旧实现 {@code SimpleClientHttpRequestFactory}（底层 {@code HttpURLConnection}）会被 JDK 静默丢弃
 *       受限头 {@code Origin}，本测试失败（会话 403 → 查询异常）；</li>
 *   <li>改用 JDK {@code HttpClient}（{@code JdkClientHttpRequestFactory}）后请求头真实送达，本测试通过。</li>
 * </ul>
 */
class OfficialLicenseOriginHeaderTest {

    private static final String VALID_CODE = "ABCD1234EFGH5678";
    private static final String SID = "c".repeat(64);

    private HttpServer server;
    private String baseUrl;

    private final AtomicReference<String> sessionMethod = new AtomicReference<>();
    private final AtomicReference<String> sessionOrigin = new AtomicReference<>();
    private final AtomicReference<String> sessionClientHeader = new AtomicReference<>();
    private final AtomicReference<String> queryMethod = new AtomicReference<>();
    private final AtomicReference<String> queryOrigin = new AtomicReference<>();
    private final AtomicReference<String> queryClientHeader = new AtomicReference<>();
    private final AtomicReference<String> queryCookie = new AtomicReference<>();
    private final AtomicReference<String> queryBody = new AtomicReference<>();

    @BeforeEach
    void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/openapi/session", exchange -> {
            sessionMethod.set(exchange.getRequestMethod());
            sessionOrigin.set(exchange.getRequestHeaders().getFirst("Origin"));
            sessionClientHeader.set(exchange.getRequestHeaders().getFirst("X-Lic-Client"));
            exchange.getRequestBody().readAllBytes();
            if (!"POST".equals(exchange.getRequestMethod())
                    || sessionOrigin.get() == null
                    || !"h5".equals(sessionClientHeader.get())) {
                respond(exchange, 403, "{\"code\":40301,\"msg\":\"当前访问方式不受支持\"}");
                return;
            }
            exchange.getResponseHeaders().add("Set-Cookie",
                    "lic_sid=" + SID + "; Path=/; Max-Age=1800; HttpOnly; Secure; SameSite=Lax");
            respond(exchange, 200, "{\"code\":0}");
        });
        server.createContext("/v1/openapi/legalquery", exchange -> {
            queryMethod.set(exchange.getRequestMethod());
            queryOrigin.set(exchange.getRequestHeaders().getFirst("Origin"));
            queryClientHeader.set(exchange.getRequestHeaders().getFirst("X-Lic-Client"));
            queryCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            queryBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (!"POST".equals(exchange.getRequestMethod())
                    || queryOrigin.get() == null
                    || !"h5".equals(queryClientHeader.get())
                    || !("lic_sid=" + SID).equals(queryCookie.get())) {
                respond(exchange, 403, "{\"code\":40301,\"msg\":\"当前访问方式不受支持\"}");
                return;
            }
            // row=null → 官方明确判定该码不存在（INVALID）
            respond(exchange, 200, "{\"code\":0,\"row\":null}");
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopStubServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    void defaultClientSendsOriginAndSessionHeadersOnWire() {
        ActivationCodeRepository codeRepository = mock(ActivationCodeRepository.class);
        ActivationCode entity = new ActivationCode();
        entity.setId(1L);
        entity.setCode(VALID_CODE);
        entity.setUsed(false);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(entity));

        // 生产构造函数：经 buildRestClient(timeoutSeconds) 构建客户端，与线上运行路径一致
        OfficialLicenseService service = new OfficialLicenseService(
                codeRepository, new ObjectMapper(), mock(RedisJsonCache.class),
                true, baseUrl + "/v1/openapi/legalquery", null, 0, 5);

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        assertTrue(result.found());
        assertTrue(result.checked(),
                "默认 JVM 参数下应能建立会话并得到官方结果，实际状态=" + entity.getOfficialStatus());
        assertEquals(OfficialCheckStatus.INVALID, entity.getOfficialStatus());
        assertEquals("POST", sessionMethod.get());
        assertEquals(baseUrl, sessionOrigin.get(),
                "会话请求必须真实发出 Origin（HttpURLConnection 会静默丢弃受限头）");
        assertEquals("h5", sessionClientHeader.get(), "会话请求必须携带 X-Lic-Client: h5");
        assertEquals("POST", queryMethod.get());
        assertEquals(baseUrl, queryOrigin.get(), "查询请求也必须真实发出 Origin");
        assertEquals("h5", queryClientHeader.get(), "查询请求必须携带 X-Lic-Client: h5");
        assertEquals("lic_sid=" + SID, queryCookie.get(), "查询请求必须携带会话 Cookie");
        assertEquals("{\"code\":\"" + VALID_CODE + "\"}", queryBody.get());
    }
}
