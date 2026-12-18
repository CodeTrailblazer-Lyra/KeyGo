package xyz.lukix.keygo.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import xyz.lukix.keygo.common.AppConstants;
import xyz.lukix.keygo.common.OfficialCheckStatus;
import xyz.lukix.keygo.entity.ActivationCode;
import xyz.lukix.keygo.repository.ActivationCodeRepository;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 官方激活码联网验证服务（统信 UOS 授权开放接口）。
 * <p>
 * 本系统的 {@code used} 字段只反映"是否在本平台申领/核销"，无法得知该码在
 * 统信官方侧的真实激活情况。本服务按码明文调用官方 {@code legalquery} 接口，把官方的
 * 使用状态、激活时间、产品名、激活设备及授权详情回写到 {@code activation_code} 表，
 * 供管理端比对是否存在"本地未使用但官方已激活"等异常。
 * <p>
 * 官方现行协议（会话引导 + POST JSON）：
 * <ol>
 *   <li><b>建会话</b>：{@code POST /v1/openapi/session}，必须带 {@code X-Lic-Client: h5} 且
 *       {@code Origin}（或 Referer）与官方站点同源，否则返回 403/40301；
 *       成功返回 {@code Set-Cookie: lic_sid=<hex>; Max-Age=1800; HttpOnly; Secure; SameSite=Lax}；</li>
 *   <li><b>查询</b>：{@code POST /v1/openapi/legalquery?_allow_anonymous=true}，
 *       {@code Cookie: lic_sid=...}，Body {@code {"code":"<清洗后的码>"}}；
 *       会话缺失或过期返回 401/40101（本服务自动重建会话并重试一次）。</li>
 * </ol>
 * 响应语义：
 * <ul>
 *   <li>200 且 row 存在：正常回填（含官方新增可选字段）；</li>
 *   <li>200 且 row 为 null：无效码（官方不存在）；</li>
 *   <li>顶层 code=400（或 HTTP 400）：无效码（序列号格式不合法）；</li>
 *   <li>401/403/405、超时、网络/解析异常：查询异常，保留上次结果不写库；</li>
 *   <li>其他顶层 code 非 0：清空官方业务字段并保留 officialCode（无效码）。</li>
 * </ul>
 * 非 UOS 格式码（清洗后不满足 16/25 位字母数字）：不发请求，本地标记 {@link OfficialCheckStatus#NON_UOS}。
 * <p>
 * 当检测到官方已激活但本地仍标记为未使用时，自动将本地状态同步为已使用，
 * 确保数据一致性（适用于线下发放后补录等场景）。
 * <p>
 * 设计约束：
 * <ul>
 *   <li><b>尽力而作</b>：网络异常/官方不可达只记日志并保留上次结果，绝不影响主流程；</li>
 *   <li><b>串行 + 间隔</b>：批量验证在专用单线程池串行执行并按 {@code interval-ms} 休眠，
 *       避免高频外呼被官方限流或封禁；非 UOS 格式码不发请求、不休眠；</li>
 *   <li><b>不重叠</b>：{@code running} 标志用 CAS 抢占，定时任务与手动全量验证互斥；</li>
 *   <li><b>少写库</b>：仅当官方相关字段（含自动同步）发生变化时才写库并刷新 checkedAt。</li>
 * </ul>
 */
@Slf4j
@Service
public class OfficialLicenseService {

    /** 官方顶层 code=0 表示查询成功 */
    private static final int OFFICIAL_OK_CODE = 0;
    /** 官方顶层 code=400 表示序列号格式错误 */
    private static final int OFFICIAL_FORMAT_ERROR_CODE = 400;
    /** 官方响应 code=40101 表示会话缺失/失效 */
    private static final int OFFICIAL_SESSION_EXPIRED_CODE = 40101;
    /** 官方 use_status=1 表示该码已被使用 */
    private static final int OFFICIAL_USED_STATUS = 1;
    /**
     * 官方以 9999999999（约公元 2286 年）表示"无限期"的哨兵值，
     * 超过此界限的时间不是真实业务时间，按空处理避免界面显示荒谬年份
     */
    private static final long MAX_MEANINGFUL_EPOCH = 4102444800L; // 2100-01-01

    /** official_product 列长度上限（与 DDL 一致） */
    private static final int MAX_PRODUCT_LENGTH = 100;
    /** official_device 列长度上限（与 DDL 一致） */
    private static final int MAX_DEVICE_LENGTH = 200;
    /** official_device_brand 列长度上限（与 DDL 一致） */
    private static final int MAX_DEVICE_BRAND_LENGTH = 100;

    /** 估算单次官方查询请求耗时（含建连/等待响应/解析），仅用于任务耗时预告 */
    private static final long EXPECTED_REQUEST_MILLIS = 800L;
    /** 估算一次会话建立请求耗时（周期性摊销） */
    private static final long EXPECTED_SESSION_MILLIS = 1000L;

    /** 会话接口握手头：官方要求的值 */
    private static final String SESSION_CLIENT_HEADER = "X-Lic-Client";
    private static final String SESSION_CLIENT_VALUE = "h5";
    /** 浏览器同源校验头：官方会话接口要求 Origin（或 Referer）与官方站点同源 */
    private static final String ORIGIN_HEADER = "Origin";
    /** 会话 Cookie 名：Set-Cookie: lic_sid=<64位hex>; Max-Age=1800; HttpOnly; Secure; SameSite=Lax */
    static final String SESSION_COOKIE_NAME = "lic_sid";
    /** 会话默认有效期（官方 Max-Age 缺省时兜底） */
    static final long SESSION_DEFAULT_TTL_SECONDS = 1800L;
    /** 会话缓存安全余量：提前刷新，避免临界过期请求失败（Max-Age=1800 → 实际缓存 1700s） */
    static final long SESSION_TTL_MARGIN_SECONDS = 100L;
    /** 实际缓存时长（毫秒）：用于估算会话重建次数 */
    private static final long SESSION_CACHE_MILLIS =
            (SESSION_DEFAULT_TTL_SECONDS - SESSION_TTL_MARGIN_SECONDS) * 1000L;
    /** 会话接口默认路径（与 legalquery 同源派生） */
    private static final String DEFAULT_SESSION_PATH = "/v1/openapi/session";
    /** UOS 官方授权码格式：清洗后仅接受 16 位或 25 位字母数字 */
    private static final Pattern UOS_CODE_PATTERN = Pattern.compile("^[0-9A-Za-z]{16}$|^[0-9A-Za-z]{25}$");
    /** 清洗时剔除的连字符与空白 */
    private static final Pattern CODE_NOISE_PATTERN = Pattern.compile("[\\s-]+");

    private final ActivationCodeRepository codeRepository;
    private final ObjectMapper objectMapper;
    private final RedisJsonCache redisJsonCache;
    private final RestClient restClient;
    private final boolean enabled;
    private final String licenseUrl;
    private final String sessionUrl;
    /** 会话接口要求的同源 Origin（由会话 URL 推导：scheme://authority） */
    private final String origin;
    private final long intervalMs;

    /** 批次任务运行标志：定时同步与手动全量验证互斥 */
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** 官方会话缓存（lic_sid + 过期时间戳），刷新时同步加锁保证只建一次 */
    private final Object sessionLock = new Object();
    private volatile String sessionId;
    private volatile long sessionExpiresAtMillis;

    /** 时间源：测试可替换为可控时钟以验证会话过期 */
    LongSupplier clock = System::currentTimeMillis;

    @Autowired
    public OfficialLicenseService(ActivationCodeRepository codeRepository,
                                  ObjectMapper objectMapper,
                                  RedisJsonCache redisJsonCache,
                                  @Value("${keygo.license.enabled:true}") boolean enabled,
                                  @Value("${keygo.license.url:https://license.chinauos.com/v1/openapi/legalquery}") String licenseUrl,
                                  @Value("${keygo.license.session-url:}") String sessionUrl,
                                  @Value("${keygo.license.interval-ms:300}") long intervalMs,
                                  @Value("${keygo.license.timeout-seconds:10}") long timeoutSeconds) {
        this(codeRepository, objectMapper, redisJsonCache, enabled, licenseUrl, sessionUrl, intervalMs,
                buildRestClient(timeoutSeconds));
    }

    /** 测试可注入已绑定 MockRestServiceServer 的 RestClient */
    OfficialLicenseService(ActivationCodeRepository codeRepository,
                           ObjectMapper objectMapper,
                           RedisJsonCache redisJsonCache,
                           boolean enabled,
                           String licenseUrl,
                           String sessionUrl,
                           long intervalMs,
                           RestClient restClient) {
        this.codeRepository = codeRepository;
        this.objectMapper = objectMapper;
        this.redisJsonCache = redisJsonCache;
        this.enabled = enabled;
        this.licenseUrl = licenseUrl;
        this.sessionUrl = (sessionUrl == null || sessionUrl.isBlank())
                ? deriveSessionUrl(licenseUrl)
                : sessionUrl.trim();
        this.origin = deriveOrigin(this.sessionUrl);
        this.intervalMs = Math.max(0, intervalMs);
        this.restClient = restClient;
    }

    /**
     * 构建官方接口 HTTP 客户端：必须基于 JDK {@link HttpClient}（{@link JdkClientHttpRequestFactory}）。
     * <p>
     * 不可使用 {@code SimpleClientHttpRequestFactory}（底层 {@code HttpURLConnection}）：JDK 默认会
     * 静默丢弃受限请求头 {@code Origin}，官方会话接口因此返回 403/40301「当前访问方式不受支持」。
     * {@code java.net.http.HttpClient} 仅限制 connection/content-length/host/expect/upgrade 等头，
     * 允许显式发送 {@code Origin}，无需任何 JVM 启动参数（如 {@code -Dsun.net.http.allowRestrictedHeaders}）。
     * <p>
     * 连接超时与读取（响应）超时均沿用 {@code keygo.license.timeout-seconds}；显式使用 HTTP/1.1，
     * 避免明文连接上的 h2c 升级差异。
     */
    private static RestClient buildRestClient(long timeoutSeconds) {
        Duration timeout = Duration.ofSeconds(Math.max(1, timeoutSeconds));
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(timeout);
        return RestClient.builder().requestFactory(factory).build();
    }

    /** 会话地址派生规则：与 legalquery 同 scheme/authority，路径固定 /v1/openapi/session */
    static String deriveSessionUrl(String licenseUrl) {
        URI uri = URI.create(licenseUrl);
        if (uri.getScheme() == null || uri.getRawAuthority() == null) {
            throw new IllegalArgumentException("keygo.license.url 必须是包含 scheme 与 host 的绝对地址: " + licenseUrl);
        }
        return uri.getScheme() + "://" + uri.getRawAuthority() + DEFAULT_SESSION_PATH;
    }

    private static String deriveOrigin(String url) {
        try {
            URI uri = URI.create(url);
            if (uri.getScheme() == null || uri.getRawAuthority() == null) {
                return null;
            }
            return uri.getScheme() + "://" + uri.getRawAuthority();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ==================== 对外能力 ====================

    /**
     * 启动时自动同步开关（{@code keygo.license.enabled}）：仅控制
     * {@link xyz.lukix.keygo.config.LicenseStartupRunner} 是否在启动时触发全量同步，
     * 管理端手动验证接口不受此开关限制。
     */
    public boolean isEnabled() {
        return enabled;
    }

    /** 当前是否有批次验证进行中 */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * 抢占批次任务执行权：仅依赖 {@code running} 的 CAS，与启动开关 {@code enabled} 无关，
     * 因此 {@code keygo.license.enabled=false} 时手动全量验证仍可发起。
     *
     * @return true 表示已抢到（调用方必须随后调用 {@link #runCheckAsync(boolean)} 或 {@link #release()}）
     */
    public boolean tryBegin() {
        return running.compareAndSet(false, true);
    }

    /** 释放批次任务执行权 */
    public void release() {
        running.set(false);
    }

    /**
     * 估算验证 {@code total} 个码的耗时（秒），按新协议校正：每次查询为一次 POST，
     * 会话按缓存有效期（Max-Age - 安全余量 = 1700s）周期性重建并摊销建会话耗时。
     * <p>
     * 非 UOS 格式码会跳过且不休眠，因此本估算按"全部码均为合法格式"取上界，仅用于给操作者心理预期。
     */
    public long estimateSeconds(long total) {
        if (total <= 0) {
            return 0;
        }
        double queryMillis = (double) total * (intervalMs + EXPECTED_REQUEST_MILLIS);
        long sessionCount = 1 + (long) (queryMillis / SESSION_CACHE_MILLIS);
        double totalMillis = queryMillis + sessionCount * EXPECTED_SESSION_MILLIS;
        return (long) Math.ceil(totalMillis / 1000D);
    }

    /**
     * 异步执行一批官方验证（由控制层在 {@link #tryBegin()} 成功后跨 Bean 调用，确保走代理生效）。
     *
     * @param includeUnused true=全量（含未申领的码），false=仅已申领的码
     */
    @Async("licenseCheckExecutor")
    public void runCheckAsync(boolean includeUnused) {
        try {
            doCheck(includeUnused);
        } finally {
            release();
        }
    }

    /**
     * 启动时执行一次官方验证：检查所有码（含未申领的），发现官方已激活但本地未使用的码时自动同步。
     * <p>
     * 若发现官方已激活但本地未使用的码，自动同步本地状态为已使用。
     */
    public void syncUsedCodesOnStartup() {
        if (!enabled) {
            log.debug("官方激活码启动同步跳过（keygo.license.enabled=false）");
            return;
        }
        if (!tryBegin()) {
            log.debug("官方激活码启动同步跳过（已有验证任务在跑）");
            return;
        }
        try {
            doCheck(true);  // true=全量检查，确保能发现并修复不一致状态
        } finally {
            release();
        }
    }

    /**
     * 单个激活码的验证结果。
     *
     * @param found   激活码是否存在
     * @param checked 本次是否得到明确结果（拿到官方响应、官方判定无效或本地判定为非 UOS 码格式）；
     *                false 表示查询异常，库中仍为上一次结果
     * @param code    最新记录；{@code found=false} 时为 null
     */
    public record SingleCheckResult(boolean found, boolean checked, ActivationCode code) {
    }

    /**
     * 单个激活码立即验证（同步阻塞，管理端“验证”按钮使用）。
     */
    public SingleCheckResult checkById(Long id) {
        Optional<ActivationCode> found = codeRepository.findById(id);
        if (found.isEmpty()) {
            return new SingleCheckResult(false, false, null);
        }
        ActivationCode code = found.get();
        CheckOutcome outcome = queryAndSave(code);
        return new SingleCheckResult(true, outcome.type() != OutcomeType.ERROR, code);
    }

    // ==================== 内部实现 ====================

    /**
     * 遍历待验证的码，逐个查询官方并回写结果。
     */
    private void doCheck(boolean includeUnused) {
        List<ActivationCode> targets = includeUnused
                ? codeRepository.findAllByOrderByIdAsc()
                : codeRepository.findByUsedTrueOrderByIdAsc();
        if (targets.isEmpty()) {
            log.info("官方激活码验证：无待验证记录（范围={}）", includeUnused ? "全量" : "已申领");
            return;
        }

        long start = System.currentTimeMillis();
        int ok = 0;
        int invalid = 0;
        int skipped = 0;
        int failed = 0;
        int synced = 0;
        log.info("官方激活码验证开始：范围={}，共 {} 个，间隔 {}ms",
                includeUnused ? "全量" : "已申领", targets.size(), intervalMs);

        for (ActivationCode code : targets) {
            if (Thread.currentThread().isInterrupted()) {
                log.warn("官方激活码验证被中断，已完成 {}/{}", ok + invalid + skipped + failed, targets.size());
                break;
            }
            CheckOutcome outcome = queryAndSave(code);
            switch (outcome.type()) {
                case FOUND -> ok++;
                case INVALID -> invalid++;
                case SKIPPED -> skipped++;
                case ERROR -> failed++;
            }
            if (outcome.synced()) {
                synced++;
            }
            // 非 UOS 格式码未发起任何外部请求，无需休眠
            if (outcome.type() != OutcomeType.SKIPPED && !sleepBetweenRequests()) {
                log.warn("官方激活码验证提前结束，已完成 {}/{}", ok + invalid + skipped + failed, targets.size());
                break;
            }
        }

        log.info("官方激活码验证完成：成功 {}，无效 {}，跳过（非 UOS 格式）{}，失败 {}，自动同步为已使用 {}，耗时 {}ms",
                ok, invalid, skipped, failed, synced, System.currentTimeMillis() - start);
        if (synced > 0) {
            redisJsonCache.evict(AppConstants.STATS_CACHE_KEY);
            log.info("已自动将 {} 个官方已激活但本地未使用的码同步为已使用状态", synced);
        }
    }

    /** 单码验证内部结果类型 */
    private enum OutcomeType {
        /** 官方查询成功且 row 存在（含 use_status 缺失的不完整数据） */
        FOUND,
        /** 官方明确判定无效（row=null / 格式错误 / 其他顶层 code 非 0） */
        INVALID,
        /** 非 UOS 码格式，未发起官方请求，仅本地标记 */
        SKIPPED,
        /** 查询异常（401/403/405、超时、网络/解析异常），未改库 */
        ERROR
    }

    /**
     * 单码验证内部结果。
     *
     * @param type    结果类型
     * @param synced  是否自动将本地状态从"未使用"同步为"已使用"（官方已激活但本地未使用时发生）
     */
    private record CheckOutcome(OutcomeType type, boolean synced) {
    }

    /**
     * 请求官方接口并回写结果；任何异常都不外抛，仅记日志（保留该码上一次的验证结果）。
     * <p>
     * 仅当官方相关字段发生变化（或首次验证）时才写库并刷新 {@code officialCheckedAt}；
     * 若官方显示已激活但本地仍为未使用，自动同步本地状态为已使用（含 fetchTime）。
     */
    private CheckOutcome queryAndSave(ActivationCode code) {
        try {
            String normalized = normalizeCode(code.getCode());
            if (!isUosCode(normalized)) {
                // 非 UOS 格式：不发请求，明确标记；已有标记则无需重复写库
                OfficialSnapshot before = OfficialSnapshot.of(code);
                applyNonUos(code);
                saveIfChanged(code, before);
                return new CheckOutcome(OutcomeType.SKIPPED, false);
            }

            OfficialQueryResult result = queryOfficial(normalized);
            OfficialSnapshot before = OfficialSnapshot.of(code);
            boolean synced = false;
            switch (result.kind()) {
                case FOUND -> synced = applyFound(code, result.row());
                case NOT_FOUND -> applyInvalid(code, OFFICIAL_OK_CODE);
                case FORMAT_INVALID -> applyInvalid(code,
                        result.topCode() != OFFICIAL_OK_CODE ? result.topCode() : OFFICIAL_FORMAT_ERROR_CODE);
                case OFFICIAL_CODE_ERROR -> applyInvalid(code, result.topCode());
            }
            saveIfChanged(code, before);
            return new CheckOutcome(
                    result.kind() == QueryKind.FOUND ? OutcomeType.FOUND : OutcomeType.INVALID, synced);
        } catch (Exception e) {
            log.warn("官方激活码验证失败，id={}：{}", code.getId(), e.toString());
            return new CheckOutcome(OutcomeType.ERROR, false);
        }
    }

    /** 字段（官方业务字段 + 本地使用状态）有变化时才写库，并刷新 officialCheckedAt */
    private void saveIfChanged(ActivationCode code, OfficialSnapshot before) {
        if (OfficialSnapshot.of(code).equals(before)) {
            return;
        }
        code.setOfficialCheckedAt(LocalDateTime.now());
        codeRepository.save(code);
    }

    /** 官方相关字段快照：用于判断一次验证是否产生变化（不含 officialCheckedAt） */
    private record OfficialSnapshot(OfficialCheckStatus status, Integer officialCode,
                                    Integer useStatus, LocalDateTime useTime,
                                    String product, String device,
                                    Integer authoLimit, Integer authoStatus,
                                    Integer fixedYears, Integer fixedMonths, Integer fixedDays,
                                    LocalDateTime fixedActiveTime, LocalDateTime fixedOverdueTime,
                                    LocalDateTime serviceStartTime, Integer authoMode,
                                    String deviceBrand, Boolean batchOfflineCode,
                                    Boolean used, LocalDateTime fetchTime) {
        static OfficialSnapshot of(ActivationCode c) {
            return new OfficialSnapshot(
                    c.getOfficialStatus(), c.getOfficialCode(),
                    c.getOfficialUseStatus(), c.getOfficialUseTime(),
                    c.getOfficialProduct(), c.getOfficialDevice(),
                    c.getOfficialAuthoLimit(), c.getOfficialAuthoStatus(),
                    c.getOfficialFixedYears(), c.getOfficialFixedMonths(), c.getOfficialFixedDays(),
                    c.getOfficialFixedActiveTime(), c.getOfficialFixedOverdueTime(),
                    c.getOfficialServiceStartTime(), c.getOfficialAuthoMode(),
                    c.getOfficialDeviceBrand(), c.getOfficialBatchOfflineCode(),
                    c.getUsed(), c.getFetchTime());
        }
    }

    /** 官方响应分类结果 */
    private enum QueryKind {
        /** 200 + row 存在 */
        FOUND,
        /** 200 + row 为 null（官方不存在该码） */
        NOT_FOUND,
        /** 顶层 code=400 或 HTTP 400（序列号格式错误） */
        FORMAT_INVALID,
        /** 其他顶层 code 非 0（保留 officialCode，清空业务字段） */
        OFFICIAL_CODE_ERROR
    }

    private record OfficialQueryResult(QueryKind kind, int topCode, OfficialRow row) {
    }

    /** 官方 row 解析结果（全部字段可选，缺字段/类型不符按 null 处理，不报错） */
    private record OfficialRow(Integer useStatus, Long useTimeEpoch,
                               String product, String device,
                               Integer authoLimit, Integer authoStatus,
                               Integer fixedYears, Integer fixedMonths, Integer fixedDays,
                               Long fixedActiveTimeEpoch, Long fixedOverdueTimeEpoch,
                               Long serviceStartTimeEpoch,
                               Integer authoMode, String deviceBrand, Boolean batchOfflineCode) {
    }

    /** 官方接口交互异常（含会话建立失败、网络/解析错误等），统一归类为查询异常 */
    private static class OfficialQueryException extends RuntimeException {
        OfficialQueryException(String message) {
            super(message);
        }

        OfficialQueryException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    // ==================== 会话管理 ====================

    private record SessionHttpResult(int status, List<String> setCookies, String body) {
    }

    private record SessionInfo(String id, long expiresAtMillis) {
    }

    /**
     * 获取可用会话 ID：命中缓存直接复用；过期/缺失时同步加锁重建（双检保证只建一次）。
     */
    private String ensureSession() {
        long now = clock.getAsLong();
        String sid = this.sessionId;
        if (sid != null && now < sessionExpiresAtMillis) {
            return sid;
        }
        synchronized (sessionLock) {
            now = clock.getAsLong();
            sid = this.sessionId;
            if (sid != null && now < sessionExpiresAtMillis) {
                return sid;
            }
            SessionInfo created = createSession();
            this.sessionId = created.id();
            this.sessionExpiresAtMillis = created.expiresAtMillis();
            log.debug("官方验证会话已建立，缓存至 {}", created.expiresAtMillis());
            return created.id();
        }
    }

    /** 仅当失效的正是当前缓存会话时清除，避免并发下误删他人刚刷新的新会话 */
    private void invalidateSession(String staleSessionId) {
        synchronized (sessionLock) {
            if (staleSessionId != null && staleSessionId.equals(this.sessionId)) {
                this.sessionId = null;
                this.sessionExpiresAtMillis = 0L;
            }
        }
    }

    /**
     * 建立官方会话：POST /v1/openapi/session，带 X-Lic-Client: h5 与同源 Origin。
     * 解析 Set-Cookie 中的 lic_sid 及 Max-Age，扣除安全余量后作为缓存有效期。
     */
    private SessionInfo createSession() {
        SessionHttpResult res;
        try {
            res = restClient.post()
                    .uri(sessionUrl)
                    .header(SESSION_CLIENT_HEADER, SESSION_CLIENT_VALUE)
                    .headers(headers -> {
                        if (origin != null) {
                            headers.set(ORIGIN_HEADER, origin);
                        }
                    })
                    .exchange((request, response) -> new SessionHttpResult(
                            response.getStatusCode().value(),
                            response.getHeaders().get(HttpHeaders.SET_COOKIE),
                            StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new OfficialQueryException("建立官方会话请求失败：" + e, e);
        }
        if (res.status() != 200) {
            throw new OfficialQueryException("建立官方会话失败：HTTP " + res.status());
        }
        Integer code = readTopCode(res.body());
        if (code == null || code != OFFICIAL_OK_CODE) {
            throw new OfficialQueryException("建立官方会话失败：响应 code=" + code);
        }
        String sid = extractCookieValue(res.setCookies(), SESSION_COOKIE_NAME);
        if (sid == null) {
            throw new OfficialQueryException("建立官方会话失败：响应缺少 " + SESSION_COOKIE_NAME + " Cookie");
        }
        long maxAgeSeconds = extractMaxAgeSeconds(res.setCookies(), SESSION_COOKIE_NAME, SESSION_DEFAULT_TTL_SECONDS);
        long ttlSeconds = Math.max(0L, maxAgeSeconds - SESSION_TTL_MARGIN_SECONDS);
        return new SessionInfo(sid, clock.getAsLong() + ttlSeconds * 1000L);
    }

    private static String extractCookieValue(List<String> setCookies, String name) {
        if (setCookies == null) {
            return null;
        }
        String prefix = name + "=";
        for (String header : setCookies) {
            if (header == null) {
                continue;
            }
            String[] parts = header.split(";");
            if (parts.length == 0) {
                continue;
            }
            String first = parts[0].trim();
            if (first.startsWith(prefix)) {
                String value = first.substring(prefix.length()).trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return null;
    }

    private static long extractMaxAgeSeconds(List<String> setCookies, String cookieName, long defaultValue) {
        if (setCookies == null) {
            return defaultValue;
        }
        String prefix = cookieName + "=";
        for (String header : setCookies) {
            if (header == null || !header.trim().startsWith(prefix)) {
                continue;
            }
            for (String part : header.split(";")) {
                String attr = part.trim();
                if (attr.regionMatches(true, 0, "Max-Age=", 0, 8)) {
                    try {
                        return Math.max(0L, Long.parseLong(attr.substring(8).trim()));
                    } catch (NumberFormatException e) {
                        return defaultValue;
                    }
                }
            }
        }
        return defaultValue;
    }

    // ==================== 官方查询（POST JSON） ====================

    private record QueryHttpResult(int status, String body) {
    }

    /**
     * 调用官方查询接口：带会话 Cookie 发起 POST；遇 401/40101 清除缓存会话、重建并重试一次。
     * 重试后仍被拒绝或任何网络/HTTP 异常均抛出 {@link OfficialQueryException}（上层按查询异常处理）。
     */
    private OfficialQueryResult queryOfficial(String normalizedCode) {
        String sid = ensureSession();
        QueryHttpResult resp = postLegalQuery(normalizedCode, sid);
        if (isSessionExpired(resp)) {
            log.debug("官方查询会话失效（HTTP {}），重建会话后重试一次", resp.status());
            invalidateSession(sid);
            sid = ensureSession();
            resp = postLegalQuery(normalizedCode, sid);
            if (isSessionExpired(resp)) {
                throw new OfficialQueryException("官方会话重建后仍被拒绝（HTTP " + resp.status() + "）");
            }
        }
        return classify(resp);
    }

    private QueryHttpResult postLegalQuery(String normalizedCode, String sessionId) {
        try {
            String json = objectMapper.writeValueAsString(Map.of("code", normalizedCode));
            URI uri = UriComponentsBuilder.fromUriString(licenseUrl)
                    .queryParam("_allow_anonymous", "true")
                    .build()
                    .encode()
                    .toUri();
            return restClient.post()
                    .uri(uri)
                    .header(SESSION_CLIENT_HEADER, SESSION_CLIENT_VALUE)
                    .headers(headers -> {
                        headers.setContentType(MediaType.APPLICATION_JSON);
                        if (origin != null) {
                            headers.set(ORIGIN_HEADER, origin);
                        }
                        headers.set(HttpHeaders.COOKIE, SESSION_COOKIE_NAME + "=" + sessionId);
                    })
                    .body(json)
                    .exchange((request, response) -> new QueryHttpResult(
                            response.getStatusCode().value(),
                            StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new OfficialQueryException("官方查询请求失败：" + e, e);
        }
    }

    /** 会话失效判定：HTTP 401 或响应体 code=40101 */
    private boolean isSessionExpired(QueryHttpResult resp) {
        if (resp.status() == 401) {
            return true;
        }
        Integer code = readTopCode(resp.body());
        return code != null && code == OFFICIAL_SESSION_EXPIRED_CODE;
    }

    /**
     * 按官方响应语义分类：
     * <ul>
     *   <li>401/403/405 或其他非 200/400 状态 → 查询异常；</li>
     *   <li>HTTP 400 → 格式不合法（无效码）；</li>
     *   <li>200：code=0 且 row 为 null → 不存在（无效码）；row 为对象 → 解析回填；
     *       code=400 → 格式不合法（无效码）；code=40101 → 会话失效（查询异常）；
     *       其他 code 非 0 → 保留 code 清空字段（无效码）；</li>
     *   <li>响应为空 / 非 JSON / 缺少 code 字段 → 查询异常。</li>
     * </ul>
     */
    private OfficialQueryResult classify(QueryHttpResult resp) {
        int status = resp.status();
        if (status == 400) {
            Integer bodyCode = readTopCode(resp.body());
            int code = (bodyCode != null && bodyCode != OFFICIAL_OK_CODE) ? bodyCode : OFFICIAL_FORMAT_ERROR_CODE;
            return new OfficialQueryResult(QueryKind.FORMAT_INVALID, code, null);
        }
        if (status != 200) {
            throw new OfficialQueryException("官方接口返回异常状态 HTTP " + status);
        }
        String body = resp.body();
        if (body == null || body.isBlank()) {
            throw new OfficialQueryException("官方接口返回空响应");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(body);
        } catch (Exception e) {
            throw new OfficialQueryException("官方接口响应不是合法 JSON：" + e.getMessage(), e);
        }
        JsonNode codeNode = root == null ? null : root.path("code");
        if (codeNode == null || !codeNode.isNumber()) {
            throw new OfficialQueryException("官方接口响应缺少 code 字段");
        }
        int topCode = codeNode.asInt();
        if (topCode == OFFICIAL_SESSION_EXPIRED_CODE) {
            throw new OfficialQueryException("官方会话失效（code=40101）");
        }
        if (topCode == OFFICIAL_FORMAT_ERROR_CODE) {
            return new OfficialQueryResult(QueryKind.FORMAT_INVALID, OFFICIAL_FORMAT_ERROR_CODE, null);
        }
        if (topCode != OFFICIAL_OK_CODE) {
            return new OfficialQueryResult(QueryKind.OFFICIAL_CODE_ERROR, topCode, null);
        }
        JsonNode row = root.path("row");
        if (row.isMissingNode() || row.isNull()) {
            return new OfficialQueryResult(QueryKind.NOT_FOUND, OFFICIAL_OK_CODE, null);
        }
        if (!row.isObject()) {
            throw new OfficialQueryException("官方接口响应 row 字段类型异常");
        }
        return new OfficialQueryResult(QueryKind.FOUND, OFFICIAL_OK_CODE, parseRow(row));
    }

    /** 解析响应体顶层 code（无法解析返回 null） */
    private Integer readTopCode(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode codeNode = root == null ? null : root.path("code");
            return codeNode != null && codeNode.isNumber() ? codeNode.asInt() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析官方 row：旧字段 + 官方新增可选字段（全部容错，缺字段/类型不符不报错） */
    private static OfficialRow parseRow(JsonNode row) {
        return new OfficialRow(
                intValue(row.path("use_status")),
                longValue(row.path("use_time")),
                text(row.path("name_cn")),
                joinNonBlank(text(row.path("manu_name")), text(row.path("manu_device_name"))),
                intValue(row.path("autho_limit")),
                intValue(row.path("status")),
                intValue(row.path("fixed_years")),
                intValue(row.path("fixed_months")),
                intValue(row.path("fixed_days")),
                longValue(row.path("fixed_active_time")),
                longValue(row.path("fixed_overdue_time")),
                longValue(row.path("service_start_time")),
                intValue(row.path("autho_mode")),
                text(row.path("device_brand")),
                booleanValue(row.path("is_batch_offline_active_code")));
    }

    // ==================== 回写规则 ====================

    /** 清空全部官方业务字段（无效码/非 UOS 格式时调用，保留 officialCode / officialStatus / checkedAt 由调用方设置） */
    private static void clearOfficialBusinessFields(ActivationCode code) {
        code.setOfficialUseStatus(null);
        code.setOfficialUseTime(null);
        code.setOfficialProduct(null);
        code.setOfficialDevice(null);
        code.setOfficialAuthoLimit(null);
        code.setOfficialAuthoStatus(null);
        code.setOfficialFixedYears(null);
        code.setOfficialFixedMonths(null);
        code.setOfficialFixedDays(null);
        code.setOfficialFixedActiveTime(null);
        code.setOfficialFixedOverdueTime(null);
        code.setOfficialServiceStartTime(null);
        code.setOfficialAuthoMode(null);
        code.setOfficialDeviceBrand(null);
        code.setOfficialBatchOfflineCode(null);
    }

    /** 非 UOS 码格式：未发起官方请求，清空官方业务字段并标记（officialCode 置空表示未请求） */
    private void applyNonUos(ActivationCode code) {
        code.setOfficialStatus(OfficialCheckStatus.NON_UOS);
        code.setOfficialCode(null);
        clearOfficialBusinessFields(code);
    }

    /**
     * 官方明确判定无效：清空官方业务字段并保留官方顶层 code（不存在时顶层 code 为 0），标记 INVALID。
     */
    private void applyInvalid(ActivationCode code, int topCode) {
        code.setOfficialStatus(OfficialCheckStatus.INVALID);
        code.setOfficialCode(topCode);
        clearOfficialBusinessFields(code);
    }

    /**
     * 官方查询成功且 row 存在：回填全部字段；官方已激活但本地未使用时自动同步本地状态为已使用。
     *
     * @return 是否发生了自动同步
     */
    private boolean applyFound(ActivationCode code, OfficialRow row) {
        code.setOfficialCode(OFFICIAL_OK_CODE);
        code.setOfficialUseStatus(row.useStatus());
        code.setOfficialUseTime(toLocalDateTime(row.useTimeEpoch()));
        code.setOfficialProduct(truncate(row.product(), MAX_PRODUCT_LENGTH));
        code.setOfficialDevice(truncate(row.device(), MAX_DEVICE_LENGTH));
        code.setOfficialAuthoLimit(row.authoLimit());
        code.setOfficialAuthoStatus(row.authoStatus());
        code.setOfficialFixedYears(row.fixedYears());
        code.setOfficialFixedMonths(row.fixedMonths());
        code.setOfficialFixedDays(row.fixedDays());
        code.setOfficialFixedActiveTime(toLocalDateTime(row.fixedActiveTimeEpoch()));
        code.setOfficialFixedOverdueTime(toLocalDateTime(row.fixedOverdueTimeEpoch()));
        code.setOfficialServiceStartTime(toLocalDateTime(row.serviceStartTimeEpoch()));
        code.setOfficialAuthoMode(row.authoMode());
        code.setOfficialDeviceBrand(truncate(row.deviceBrand(), MAX_DEVICE_BRAND_LENGTH));
        code.setOfficialBatchOfflineCode(row.batchOfflineCode());
        code.setOfficialStatus(row.useStatus() == null
                ? OfficialCheckStatus.ERROR
                : (row.useStatus() == OFFICIAL_USED_STATUS ? OfficialCheckStatus.USED : OfficialCheckStatus.UNUSED));

        // 检测并修复不一致：官方已激活但本地未使用
        boolean synced = false;
        if (!Boolean.TRUE.equals(code.getUsed())
                && row.useStatus() != null && row.useStatus() == OFFICIAL_USED_STATUS) {
            code.setUsed(true);
            LocalDateTime officialTime = toLocalDateTime(row.useTimeEpoch());
            code.setFetchTime(officialTime != null ? officialTime : LocalDateTime.now());
            synced = true;
            log.info("自动同步：激活码 {}（id={}）官方已激活，本地状态已更新为已使用",
                    code.getCode(), code.getId());
        }
        return synced;
    }

    // ==================== 解析工具 ====================

    /** 按官方规则清洗激活码：去掉空白与连字符并转大写 */
    static String normalizeCode(String raw) {
        if (raw == null) {
            return "";
        }
        return CODE_NOISE_PATTERN.matcher(raw).replaceAll("").toUpperCase(Locale.ROOT);
    }

    /** 是否为官方接受的 UOS 授权码格式（清洗后 16 位或 25 位字母数字） */
    static boolean isUosCode(String normalized) {
        return normalized != null && UOS_CODE_PATTERN.matcher(normalized).matches();
    }

    /** epoch 秒转本地时间；0/负值与"无限期"哨兵值按空处理 */
    private static LocalDateTime toLocalDateTime(Long epochSeconds) {
        if (epochSeconds == null || epochSeconds <= 0 || epochSeconds > MAX_MEANINGFUL_EPOCH) {
            return null;
        }
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneId.systemDefault());
    }

    private static String text(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return null;
        }
        String value = node.asText().trim();
        return value.isEmpty() ? null : value;
    }

    /** 容错整数解析：数字或纯数字字符串，其他返回 null */
    private static Integer intValue(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.asInt();
        }
        if (node.isTextual()) {
            try {
                return Integer.parseInt(node.asText().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** 容错长整数解析：数字或纯数字字符串，其他返回 null */
    private static Long longValue(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.asLong();
        }
        if (node.isTextual()) {
            try {
                return Long.parseLong(node.asText().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** 容错布尔解析：布尔值、0/1 数字或 "true"/"false"/"1"/"0" 字符串，其他返回 null */
    private static Boolean booleanValue(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isNumber()) {
            return node.asInt() != 0;
        }
        if (node.isTextual()) {
            String value = node.asText().trim().toLowerCase(Locale.ROOT);
            if ("true".equals(value) || "1".equals(value)) {
                return Boolean.TRUE;
            }
            if ("false".equals(value) || "0".equals(value)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    /** 拼接厂商与设备名，任一为空时只取另一个 */
    private static String joinNonBlank(String first, String second) {
        if (first == null) {
            return second;
        }
        return second == null ? first : first + " / " + second;
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    /**
     * 批次请求间隔休眠。
     *
     * @return false 表示线程被中断（已恢复中断标志，调用方应停止本轮验证）
     */
    private boolean sleepBetweenRequests() {
        if (intervalMs <= 0) {
            return true;
        }
        try {
            Thread.sleep(intervalMs);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
