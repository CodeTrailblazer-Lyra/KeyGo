package xyz.lukix.keygo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import xyz.lukix.keygo.common.OfficialCheckStatus;
import xyz.lukix.keygo.entity.ActivationCode;
import xyz.lukix.keygo.repository.ActivationCodeRepository;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * 官方验证服务新协议（会话引导 + POST JSON）行为测试。
 * <p>
 * 通过 {@link MockRestServiceServer} 模拟官方接口，覆盖：
 * 会话建立与复用、401 重建并重试一次、row=null→无效码、code=400→无效码、
 * 非 UOS 码跳过不发请求、新字段解析及容错、结果未变化不写库、查询异常保留上次结果。
 */
class OfficialLicenseServiceTest {

    private static final String LICENSE_URL = "https://license.chinauos.com/v1/openapi/legalquery";
    private static final String SESSION_URL = "https://license.chinauos.com/v1/openapi/session";
    private static final String QUERY_URL = LICENSE_URL + "?_allow_anonymous=true";
    private static final String ORIGIN = "https://license.chinauos.com";
    private static final String SID_1 = "a".repeat(64);
    private static final String SID_2 = "b".repeat(64);
    private static final String VALID_CODE_16 = "ABCD1234EFGH5678";
    private static final String VALID_CODE_25 = "9AAAU9AAY3PKNUX5DMHLZQ8XR";

    private ActivationCodeRepository codeRepository;
    private RedisJsonCache redisJsonCache;
    private MockRestServiceServer server;
    private OfficialLicenseService service;

    @BeforeEach
    void setUp() {
        codeRepository = mock(ActivationCodeRepository.class);
        redisJsonCache = mock(RedisJsonCache.class);
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        service = newService(builder.build(), 0);
    }

    private OfficialLicenseService newService(RestClient restClient, long intervalMs) {
        return newService(true, restClient, intervalMs);
    }

    private OfficialLicenseService newService(boolean enabled, RestClient restClient, long intervalMs) {
        return new OfficialLicenseService(codeRepository, new ObjectMapper(), redisJsonCache,
                enabled, LICENSE_URL, null, intervalMs, restClient);
    }

    private static ActivationCode entity(long id, String code) {
        ActivationCode entity = new ActivationCode();
        entity.setId(id);
        entity.setCode(code);
        entity.setUsed(false);
        return entity;
    }

    private static HttpHeaders sessionCookie(String sid) {
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.SET_COOKIE,
                "lic_sid=" + sid + "; Path=/; Max-Age=1800; HttpOnly; Secure; SameSite=Lax");
        return headers;
    }

    /** 期望一次成功建会话请求（校验握手头与 Origin） */
    private void expectSession(String sid) {
        server.expect(requestTo(SESSION_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Lic-Client", "h5"))
                .andExpect(header("Origin", ORIGIN))
                .andRespond(withSuccess("{\"code\":0}", MediaType.APPLICATION_JSON)
                        .headers(sessionCookie(sid)));
    }

    /** 期望一次携带会话 Cookie 的 POST JSON 查询请求 */
    private void expectQuery(String expectedCode, String sid, String responseJson) {
        server.expect(requestTo(QUERY_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Lic-Client", "h5"))
                .andExpect(header("Cookie", "lic_sid=" + sid))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().string("{\"code\":\"" + expectedCode + "\"}"))
                .andRespond(withSuccess(responseJson, MediaType.APPLICATION_JSON));
    }

    private static LocalDateTime epochToLocal(long epochSeconds) {
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneId.systemDefault());
    }

    // ==================== 会话管理 ====================

    @Test
    void establishesSessionOnceAndReusesItAcrossQueries() {
        ActivationCode first = entity(1L, VALID_CODE_16);
        ActivationCode second = entity(2L, VALID_CODE_25);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(first));
        when(codeRepository.findById(2L)).thenReturn(Optional.of(second));

        expectSession(SID_1);
        expectQuery(VALID_CODE_16, SID_1, "{\"code\":0,\"row\":{\"use_status\":2,\"name_cn\":\"统信桌面操作系统\"}}");
        expectQuery(VALID_CODE_25, SID_1, "{\"code\":0,\"row\":null}");

        OfficialLicenseService.SingleCheckResult r1 = service.checkById(1L);
        OfficialLicenseService.SingleCheckResult r2 = service.checkById(2L);

        server.verify();
        assertTrue(r1.found());
        assertTrue(r1.checked());
        assertEquals(OfficialCheckStatus.UNUSED, first.getOfficialStatus());
        assertEquals("统信桌面操作系统", first.getOfficialProduct());

        assertTrue(r2.checked());
        assertEquals(OfficialCheckStatus.INVALID, second.getOfficialStatus());
    }

    @Test
    void rebuildsSessionAndRetriesOnceWhenServerReturns401() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        expectSession(SID_1);
        server.expect(requestTo(QUERY_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Cookie", "lic_sid=" + SID_1))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":40101}"));
        expectSession(SID_2);
        expectQuery(VALID_CODE_16, SID_2,
                "{\"code\":0,\"row\":{\"use_status\":1,\"use_time\":1793520000,\"name_cn\":\"统信桌面操作系统\"}}");

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertTrue(result.checked());
        assertEquals(OfficialCheckStatus.USED, code.getOfficialStatus());
        assertEquals(0, code.getOfficialCode());
        assertEquals(epochToLocal(1793520000L), code.getOfficialUseTime());
        // 官方已激活但本地未使用 → 自动同步为已使用
        assertTrue(code.getUsed());
        assertEquals(epochToLocal(1793520000L), code.getFetchTime());
        verify(codeRepository).save(code);
    }

    @Test
    void second401AfterRebuildIsTreatedAsQueryErrorWithoutTouchingEntity() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        LocalDateTime oldCheckedAt = LocalDateTime.of(2026, 1, 1, 0, 0);
        code.setOfficialStatus(OfficialCheckStatus.UNUSED);
        code.setOfficialCode(0);
        code.setOfficialUseStatus(2);
        code.setOfficialProduct("old");
        code.setOfficialCheckedAt(oldCheckedAt);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        expectSession(SID_1);
        server.expect(requestTo(QUERY_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).body("{\"code\":40101}"));
        expectSession(SID_2);
        server.expect(requestTo(QUERY_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Cookie", "lic_sid=" + SID_2))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON).body("{\"code\":40101}"));

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertTrue(result.found());
        assertFalse(result.checked(), "重试后仍 401 应视为查询异常，保留上次结果");
        assertEquals(OfficialCheckStatus.UNUSED, code.getOfficialStatus());
        assertEquals("old", code.getOfficialProduct());
        assertEquals(oldCheckedAt, code.getOfficialCheckedAt());
        verify(codeRepository, never()).save(any());
    }

    @Test
    void sessionIsRebuiltAfterCachedTtlExpires() {
        long[] now = {1_000_000_000L};
        service.clock = () -> now[0];

        ActivationCode first = entity(1L, VALID_CODE_16);
        ActivationCode second = entity(2L, VALID_CODE_16);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(first));
        when(codeRepository.findById(2L)).thenReturn(Optional.of(second));

        expectSession(SID_1);
        expectQuery(VALID_CODE_16, SID_1, "{\"code\":0,\"row\":null}");
        expectSession(SID_2);
        expectQuery(VALID_CODE_16, SID_2, "{\"code\":0,\"row\":null}");

        service.checkById(1L);
        // Max-Age=1800 扣除 100s 安全余量 → 缓存 1700s，推进 1701s 后必须重建
        now[0] += 1_701_000L;
        service.checkById(2L);

        server.verify();
        assertEquals(OfficialCheckStatus.INVALID, first.getOfficialStatus());
        assertEquals(OfficialCheckStatus.INVALID, second.getOfficialStatus());
    }

    @Test
    void sessionFailureIsTreatedAsQueryError() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        LocalDateTime oldCheckedAt = LocalDateTime.of(2026, 1, 1, 0, 0);
        code.setOfficialCheckedAt(oldCheckedAt);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        server.expect(requestTo(SESSION_URL))
                .andRespond(withStatus(HttpStatus.FORBIDDEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":40301,\"msg\":\"当前访问方式不受支持\"}"));

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertTrue(result.found());
        assertFalse(result.checked());
        assertNull(code.getOfficialStatus());
        assertEquals(oldCheckedAt, code.getOfficialCheckedAt());
        verify(codeRepository, never()).save(any());
    }

    // ==================== 响应语义 ====================

    @Test
    void rowNullMeansInvalidCodeAndClearsPreviousOfficialFields() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        code.setOfficialStatus(OfficialCheckStatus.UNUSED);
        code.setOfficialUseStatus(2);
        code.setOfficialProduct("旧产品");
        code.setOfficialDevice("旧设备");
        code.setOfficialAuthoMode(1);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        expectSession(SID_1);
        expectQuery(VALID_CODE_16, SID_1, "{\"code\":0,\"row\":null}");

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertTrue(result.checked());
        assertEquals(OfficialCheckStatus.INVALID, code.getOfficialStatus());
        assertEquals(0, code.getOfficialCode());
        assertNull(code.getOfficialUseStatus());
        assertNull(code.getOfficialProduct());
        assertNull(code.getOfficialDevice());
        assertNull(code.getOfficialAuthoMode());
        assertNotNull(code.getOfficialCheckedAt());
        verify(codeRepository).save(code);
    }

    @Test
    void bodyCode400WithHttp200MeansInvalidCode() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        expectSession(SID_1);
        expectQuery(VALID_CODE_16, SID_1,
                "{\"code\":400,\"msg\":\"序列号格式错误\",\"trace_id\":\"abc\"}");

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertTrue(result.checked());
        assertEquals(OfficialCheckStatus.INVALID, code.getOfficialStatus());
        assertEquals(400, code.getOfficialCode());
        assertNull(code.getOfficialUseStatus());
        assertNotNull(code.getOfficialCheckedAt());
        verify(codeRepository).save(code);
    }

    @Test
    void http400MeansInvalidCode() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        expectSession(SID_1);
        server.expect(requestTo(QUERY_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":400,\"msg\":\"序列号格式错误\"}"));

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertTrue(result.checked());
        assertEquals(OfficialCheckStatus.INVALID, code.getOfficialStatus());
        assertEquals(400, code.getOfficialCode());
    }

    @Test
    void otherNonZeroCodeClearsBusinessFieldsAndKeepsOfficialCode() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        code.setOfficialStatus(OfficialCheckStatus.UNUSED);
        code.setOfficialUseStatus(2);
        code.setOfficialProduct("旧产品");
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        expectSession(SID_1);
        expectQuery(VALID_CODE_16, SID_1, "{\"code\":40404,\"msg\":\"码不存在\"}");

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertTrue(result.checked());
        assertEquals(OfficialCheckStatus.INVALID, code.getOfficialStatus());
        assertEquals(40404, code.getOfficialCode());
        assertNull(code.getOfficialUseStatus());
        assertNull(code.getOfficialProduct());
        assertNotNull(code.getOfficialCheckedAt());
    }

    @Test
    void forbiddenResponseKeepsLastResult() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        LocalDateTime oldCheckedAt = LocalDateTime.of(2026, 1, 1, 0, 0);
        code.setOfficialStatus(OfficialCheckStatus.UNUSED);
        code.setOfficialCode(0);
        code.setOfficialUseStatus(2);
        code.setOfficialProduct("上次成功结果");
        code.setOfficialCheckedAt(oldCheckedAt);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        expectSession(SID_1);
        server.expect(requestTo(QUERY_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.FORBIDDEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":40301,\"msg\":\"forbidden\"}"));

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertFalse(result.checked());
        assertEquals(OfficialCheckStatus.UNUSED, code.getOfficialStatus());
        assertEquals("上次成功结果", code.getOfficialProduct());
        assertEquals(oldCheckedAt, code.getOfficialCheckedAt());
        verify(codeRepository, never()).save(any());
    }

    // ==================== 码格式校验 ====================

    @Test
    void nonUosCodeIsSkippedWithoutAnyHttpRequest() {
        ActivationCode code = entity(1L, "legacy-code-01");
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        // 没有任何 mock 期望 → 若发出了请求 MockRestServiceServer 会直接报错
        server.verify();
        assertTrue(result.found());
        assertTrue(result.checked(), "本地明确判定为非 UOS 码格式，属于已得到结果");
        assertEquals(OfficialCheckStatus.NON_UOS, code.getOfficialStatus());
        assertNull(code.getOfficialCode(), "未发起请求，officialCode 置空");
        assertNotNull(code.getOfficialCheckedAt());
        verify(codeRepository, times(1)).save(code);

        // 再次验证结果未变化 → 不重复写库，也不再发起请求
        service.checkById(1L);
        server.verify();
        verify(codeRepository, times(1)).save(code);
    }

    @Test
    void hyphenatedAndLowercaseCodeIsNormalizedBeforeQuery() {
        ActivationCode code = entity(1L, "abcd-1234-efgh-5678");
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        expectSession(SID_1);
        expectQuery("ABCD1234EFGH5678", SID_1, "{\"code\":0,\"row\":null}");

        service.checkById(1L);

        server.verify();
        assertEquals(OfficialCheckStatus.INVALID, code.getOfficialStatus());
    }

    @Test
    void normalizeAndFormatRules() {
        assertEquals("ABCD1234EFGH5678", OfficialLicenseService.normalizeCode(" abcd-1234 efgh-5678 "));
        assertEquals("", OfficialLicenseService.normalizeCode(null));
        assertTrue(OfficialLicenseService.isUosCode("ABCD1234EFGH5678"));
        assertTrue(OfficialLicenseService.isUosCode(VALID_CODE_25));
        assertFalse(OfficialLicenseService.isUosCode("ABCD1234EFGH567"));
        assertFalse(OfficialLicenseService.isUosCode("ABCD1234EFGH56789"));
        assertFalse(OfficialLicenseService.isUosCode("ABCD1234EFGH5678-"));
        assertFalse(OfficialLicenseService.isUosCode(""));
    }

    @Test
    void deriveSessionUrlUsesSameOriginAsLicenseUrl() {
        assertEquals("https://license.chinauos.com/v1/openapi/session",
                OfficialLicenseService.deriveSessionUrl("https://license.chinauos.com/v1/openapi/legalquery"));
        assertEquals("http://127.0.0.1:8080/v1/openapi/session",
                OfficialLicenseService.deriveSessionUrl("http://127.0.0.1:8080/custom/legalquery"));
    }

    // ==================== 字段解析 ====================

    @Test
    void parsesExistingAndNewOfficialFields() {
        ActivationCode code = entity(1L, VALID_CODE_25);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        String row = """
                {
                  "code": 0,
                  "row": {
                    "use_status": 1,
                    "use_time": 1793520000,
                    "name_cn": "统信桌面操作系统 V20 专业版 全架构",
                    "manu_name": "联想",
                    "manu_device_name": "ThinkPad X1",
                    "autho_limit": 2,
                    "status": 2,
                    "fixed_years": 1,
                    "fixed_months": 0,
                    "fixed_days": 30,
                    "fixed_active_time": 0,
                    "fixed_overdue_time": 1796000000,
                    "service_start_time": 1793500000,
                    "autho_mode": 2,
                    "device_brand": "Lenovo",
                    "is_batch_offline_active_code": true
                  }
                }
                """;
        expectSession(SID_1);
        expectQuery(VALID_CODE_25, SID_1, row);

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertTrue(result.checked());
        assertEquals(OfficialCheckStatus.USED, code.getOfficialStatus());
        assertEquals(0, code.getOfficialCode());
        assertEquals(1, code.getOfficialUseStatus());
        assertEquals(epochToLocal(1793520000L), code.getOfficialUseTime());
        assertEquals("统信桌面操作系统 V20 专业版 全架构", code.getOfficialProduct());
        assertEquals("联想 / ThinkPad X1", code.getOfficialDevice());
        assertEquals(2, code.getOfficialAuthoLimit());
        assertEquals(2, code.getOfficialAuthoStatus());
        assertEquals(1, code.getOfficialFixedYears());
        assertEquals(0, code.getOfficialFixedMonths());
        assertEquals(30, code.getOfficialFixedDays());
        // fixed_active_time=0 按空处理；其余时间字段按系统时区转 LocalDateTime
        assertNull(code.getOfficialFixedActiveTime());
        assertEquals(epochToLocal(1796000000L), code.getOfficialFixedOverdueTime());
        assertEquals(epochToLocal(1793500000L), code.getOfficialServiceStartTime());
        assertEquals(2, code.getOfficialAuthoMode());
        assertEquals("Lenovo", code.getOfficialDeviceBrand());
        assertEquals(Boolean.TRUE, code.getOfficialBatchOfflineCode());
        assertTrue(code.getUsed());
    }

    @Test
    void toleratesMissingOrMistypedOptionalFields() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        expectSession(SID_1);
        expectQuery(VALID_CODE_16, SID_1, "{\"code\":0,\"row\":{\"use_status\":2,\"name_cn\":\"仅基础字段\"}}");

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertTrue(result.checked());
        assertEquals(OfficialCheckStatus.UNUSED, code.getOfficialStatus());
        assertEquals("仅基础字段", code.getOfficialProduct());
        assertNull(code.getOfficialUseTime());
        assertNull(code.getOfficialDevice());
        assertNull(code.getOfficialAuthoLimit());
        assertNull(code.getOfficialAuthoStatus());
        assertNull(code.getOfficialFixedYears());
        assertNull(code.getOfficialFixedMonths());
        assertNull(code.getOfficialFixedDays());
        assertNull(code.getOfficialFixedActiveTime());
        assertNull(code.getOfficialFixedOverdueTime());
        assertNull(code.getOfficialServiceStartTime());
        assertNull(code.getOfficialAuthoMode());
        assertNull(code.getOfficialDeviceBrand());
        assertNull(code.getOfficialBatchOfflineCode());
        assertFalse(code.getUsed(), "官方未使用 → 不改动本地使用状态");
        verifyNoInteractions(redisJsonCache);
    }

    @Test
    void tolerantParsingAcceptsNumericStringsAndIntegerFlags() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        String row = """
                {
                  "code": 0,
                  "row": {
                    "use_status": "2",
                    "autho_limit": "2",
                    "status": "2",
                    "fixed_years": "3",
                    "autho_mode": "1",
                    "is_batch_offline_active_code": 1,
                    "fixed_active_time": "1793520000",
                    "fixed_overdue_time": 9999999999
                  }
                }
                """;
        expectSession(SID_1);
        expectQuery(VALID_CODE_16, SID_1, row);

        service.checkById(1L);

        server.verify();
        assertEquals(OfficialCheckStatus.UNUSED, code.getOfficialStatus());
        assertEquals(2, code.getOfficialUseStatus());
        assertEquals(2, code.getOfficialAuthoLimit());
        assertEquals(2, code.getOfficialAuthoStatus());
        assertEquals(3, code.getOfficialFixedYears());
        assertEquals(1, code.getOfficialAuthoMode());
        assertEquals(Boolean.TRUE, code.getOfficialBatchOfflineCode());
        assertEquals(epochToLocal(1793520000L), code.getOfficialFixedActiveTime());
        // 9999999999 为官方"无限期"哨兵值，超过 2100 年按空处理
        assertNull(code.getOfficialFixedOverdueTime());
    }

    @Test
    void unchangedResultDoesNotTriggerRepositorySave() {
        ActivationCode code = entity(1L, VALID_CODE_16);
        LocalDateTime oldCheckedAt = LocalDateTime.of(2026, 1, 1, 0, 0);
        code.setOfficialStatus(OfficialCheckStatus.UNUSED);
        code.setOfficialCode(0);
        code.setOfficialUseStatus(2);
        code.setOfficialProduct("X");
        code.setOfficialCheckedAt(oldCheckedAt);
        when(codeRepository.findById(1L)).thenReturn(Optional.of(code));

        expectSession(SID_1);
        expectQuery(VALID_CODE_16, SID_1, "{\"code\":0,\"row\":{\"use_status\":2,\"name_cn\":\"X\"}}");

        OfficialLicenseService.SingleCheckResult result = service.checkById(1L);

        server.verify();
        assertTrue(result.checked());
        verify(codeRepository, never()).save(any());
        assertEquals(oldCheckedAt, code.getOfficialCheckedAt(), "结果未变化时不刷新 checkedAt");
        assertEquals(OfficialCheckStatus.UNUSED, code.getOfficialStatus());
    }

    @Test
    void missingIdReturnsNotFoundWithoutRequest() {
        when(codeRepository.findById(99L)).thenReturn(Optional.empty());

        OfficialLicenseService.SingleCheckResult result = service.checkById(99L);

        server.verify();
        assertFalse(result.found());
        assertFalse(result.checked());
        assertNull(result.code());
    }

    // ==================== 启动开关与手动验证 ====================

    @Test
    void manualBatchCheckCanStartEvenWhenStartupSyncDisabled() {
        OfficialLicenseService disabled = newService(false, RestClient.builder().build(), 0);

        assertFalse(disabled.isEnabled());
        assertFalse(disabled.isRunning());

        assertTrue(disabled.tryBegin(), "enabled=false 只跳过启动同步，不应拦截手动全量验证");
        assertTrue(disabled.isRunning(), "抢占成功后 running 应为 true（/official-check/running 依赖此状态）");
        assertFalse(disabled.tryBegin(), "已有任务进行中时再次抢占应失败（对应接口 409）");

        disabled.release();
        assertFalse(disabled.isRunning());
        assertTrue(disabled.tryBegin(), "释放后可再次发起");
        disabled.release();
    }

    @Test
    void startupSyncIsSkippedWhenDisabledAndRunsWhenEnabled() {
        // enabled=false：启动同步直接跳过，不访问库、不占用 running
        OfficialLicenseService disabled = newService(false, RestClient.builder().build(), 0);
        disabled.syncUsedCodesOnStartup();
        assertFalse(disabled.isRunning());
        verifyNoInteractions(codeRepository);

        // enabled=true：启动同步执行全量检查（库为空 → 无外呼），结束后 running 归位
        OfficialLicenseService enabledService = newService(true, RestClient.builder().build(), 0);
        when(codeRepository.findAllByOrderByIdAsc()).thenReturn(List.of());
        enabledService.syncUsedCodesOnStartup();
        verify(codeRepository).findAllByOrderByIdAsc();
        assertFalse(enabledService.isRunning());
    }

    // ==================== 工具方法 ====================

    @Test
    void estimateSecondsAccountsForNewProtocolAndSessionOverhead() {
        RestClient restClient = RestClient.builder().build();
        OfficialLicenseService service300 = newService(restClient, 300);

        assertEquals(0, service300.estimateSeconds(0));
        // 1 个码：建会话 1000ms + 查询(300ms 间隔 + 800ms 耗时) = 2100ms → 3s
        assertEquals(3, service300.estimateSeconds(1));
        // 1000 个码：1000*1100ms + 1 次会话(落在 1700s 缓存内) 1000ms = 1,101,000ms → 1101s
        assertEquals(1101, service300.estimateSeconds(1000));
    }
}
