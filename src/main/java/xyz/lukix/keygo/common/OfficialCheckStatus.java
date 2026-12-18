package xyz.lukix.keygo.common;

/**
 * 官方（统信 UOS）联网验证状态（管理端视图状态枚举）。
 * <p>
 * 与 {@code OfficialStatusResponse.status} 一一对应，前端可据此分支渲染：
 * <ul>
 *   <li>{@link #NEVER_CHECKED}：未验证（从未得到过官方结果，含从未发起或仅查询异常）</li>
 *   <li>{@link #USED}：官方查询成功且 use_status=1（官方侧已使用）</li>
 *   <li>{@link #UNUSED}：官方查询成功且 use_status 非 1（官方侧未使用）</li>
 *   <li>{@link #INVALID}：无效码（官方不存在 / 格式不合法 / 官方顶层 code 非 0）</li>
 *   <li>{@link #NON_UOS}：非 UOS 码格式（本地预校验未通过，未发起官方请求）</li>
 *   <li>{@link #ERROR}：查询异常（官方数据不完整等异常状态）</li>
 * </ul>
 */
public enum OfficialCheckStatus {

    NEVER_CHECKED("未验证"),
    USED("已使用"),
    UNUSED("未使用"),
    INVALID("无效码"),
    NON_UOS("非 UOS 码格式"),
    ERROR("查询异常");

    private final String text;

    OfficialCheckStatus(String text) {
        this.text = text;
    }

    /** 面向界面的展示文案 */
    public String text() {
        return text;
    }
}
