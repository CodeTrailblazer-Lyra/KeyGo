package xyz.lukix.keygo.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import xyz.lukix.keygo.common.ApiResponse;
import xyz.lukix.keygo.repository.ActivationCodeRepository;
import xyz.lukix.keygo.service.ActivationCodeService;
import xyz.lukix.keygo.service.ActivationLogService;
import xyz.lukix.keygo.service.OfficialLicenseService;
import xyz.lukix.keygo.service.OperationLogService;
import xyz.lukix.keygo.service.RedisJsonCache;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 缺陷回归：{@code keygo.license.enabled=false}（默认 dev 配置）时，手动全量验证接口不应误报 409。
 * <p>
 * 修复前 {@code OfficialLicenseService.tryBegin()} 把启动开关 {@code enabled} 当成手动门禁，
 * 导致接口恒返回 409「已有官方验证任务进行中」；修复后仅受 {@code running} 互斥控制。
 */
class AdminCodesControllerOfficialCheckTest {

    private static OfficialLicenseService disabledService(ActivationCodeRepository codeRepository) {
        return new OfficialLicenseService(codeRepository, new ObjectMapper(), mock(RedisJsonCache.class),
                false, "http://127.0.0.1:1/v1/openapi/legalquery", null, 0, 1);
    }

    @Test
    void manualFullCheckStartsWhenStartupSyncDisabled() {
        ActivationCodeRepository codeRepository = mock(ActivationCodeRepository.class);
        when(codeRepository.findAllByOrderByIdAsc()).thenReturn(List.of());
        OfficialLicenseService service = disabledService(codeRepository);

        ActivationCodeService activationCodeService = mock(ActivationCodeService.class);
        when(activationCodeService.getStats()).thenReturn(new ActivationCodeService.Stats(0, 0, 0));
        OperationLogService operationLogService = mock(OperationLogService.class);
        AdminCodesController controller = new AdminCodesController(
                activationCodeService, mock(ActivationLogService.class), operationLogService, service);

        ApiResponse<AdminCodesController.OfficialCheckResponse> resp = controller.startOfficialCheck(null);

        assertEquals(0, resp.code(), "enabled=false 时手动全量验证应可发起，不应误报 409");
        assertEquals("已发起全量验证，预计 0 秒后完成", resp.message());
        assertNotNull(resp.data());
        assertTrue(resp.data().accepted());
        assertEquals(0L, resp.data().total());
        // 测试中直接调用非代理对象，doCheck 同步执行完并释放执行权
        assertFalse(service.isRunning());
        verify(operationLogService).record(null, "OFFICIAL_CHECK_ALL", null, "发起全量官方验证 0 个");
    }

    @Test
    void manualFullCheckStillReturns409WhileAnotherBatchIsRunning() {
        ActivationCodeRepository codeRepository = mock(ActivationCodeRepository.class);
        OfficialLicenseService service = disabledService(codeRepository);
        assertTrue(service.tryBegin(), "模拟已有批次在跑");

        ActivationCodeService activationCodeService = mock(ActivationCodeService.class);
        OperationLogService operationLogService = mock(OperationLogService.class);
        AdminCodesController controller = new AdminCodesController(
                activationCodeService, mock(ActivationLogService.class), operationLogService, service);

        ApiResponse<AdminCodesController.OfficialCheckResponse> resp = controller.startOfficialCheck(null);

        assertEquals(409, resp.code());
        assertTrue(service.isRunning(), "被 409 拒绝时不应释放已有任务的执行权");
        verify(operationLogService, never()).record(any(), any(), any(), any());
        service.release();
    }
}
