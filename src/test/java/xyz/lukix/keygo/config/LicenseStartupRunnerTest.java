package xyz.lukix.keygo.config;

import org.junit.jupiter.api.Test;
import xyz.lukix.keygo.service.OfficialLicenseService;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 启动同步门禁测试：{@code keygo.license.enabled} 只控制启动时是否触发全量同步；
 * 手动验证接口由 {@link OfficialLicenseService#tryBegin()} 的 running 互斥单独控制。
 */
class LicenseStartupRunnerTest {

    @Test
    void startupSyncIsSkippedWhenDisabled() {
        OfficialLicenseService service = mock(OfficialLicenseService.class);
        when(service.isEnabled()).thenReturn(false);
        LicenseStartupRunner runner = new LicenseStartupRunner(service);

        runner.run(null);

        verify(service, never()).tryBegin();
        verify(service, never()).runCheckAsync(true);
    }

    @Test
    void startupSyncRunsFullCheckWhenEnabled() {
        OfficialLicenseService service = mock(OfficialLicenseService.class);
        when(service.isEnabled()).thenReturn(true);
        when(service.tryBegin()).thenReturn(true);
        LicenseStartupRunner runner = new LicenseStartupRunner(service);

        runner.run(null);

        verify(service).tryBegin();
        verify(service).runCheckAsync(true);
    }

    @Test
    void startupSyncSkippedWhenAnotherBatchAlreadyRunning() {
        OfficialLicenseService service = mock(OfficialLicenseService.class);
        when(service.isEnabled()).thenReturn(true);
        when(service.tryBegin()).thenReturn(false);
        LicenseStartupRunner runner = new LicenseStartupRunner(service);

        runner.run(null);

        verify(service, never()).runCheckAsync(true);
    }
}
