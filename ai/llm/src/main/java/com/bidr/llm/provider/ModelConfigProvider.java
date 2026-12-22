package com.bidr.llm.provider;

/**
 * 模型配置提供者接口。
 * <p>
 * 为可刷新模型包装器提供按用途（purpose）区分的模型配置查询能力，
 * 具体实现可以基于数据库、配置文件或远端配置中心。
 * </p>
 *
 * @author Sharp
 */
public interface ModelConfigProvider {

    /**
     * 获取指定用途的 API 基础 URL
     *
     * @param purposeType 用途类型
     * @return API 基础 URL
     */
    String getBaseUrl(String purposeType);

    /**
     * 获取指定用途下某用户可用的 API Key
     *
     * @param purposeType 用途类型
     * @param userId      用户ID，可为 null（由实现决定回退策略）
     * @return API Key 字符串
     */
    String getApiKey(String purposeType, Long userId);

    /**
     * 获取指定用途的模型代码
     *
     * @param purposeType 用途类型
     * @return 模型代码
     */
    String getModelName(String purposeType);

    /**
     * 获取指定用途的超时时间（秒）
     *
     * @param purposeType 用途类型
     * @return 超时秒数
     */
    long getTimeoutSeconds(String purposeType);

    /**
     * 获取指定用途的配置签名（不含 API Key），用于热刷新时判断配置是否变化
     *
     * @param purposeType 用途类型
     * @return 配置签名
     */
    String getConfigSignatureWithoutKey(String purposeType);

    /**
     * 候选模型清单（2026-12 页面级模型切换）：指定用途允许前端选择的模型名列表，
     * 非空时第一项充当默认地板（现取模型名空白时的兜底）。
     * <p>
     * default 返回空清单＝功能未启用——业务自实现本接口的零兼容成本（不必逐家补方法）；
     * 框架装配的 {@link DbAwareModelConfigProvider} 按 {@code llm.models} 配置供给。
     * 返回清单调用方可直接持有，实现应返回不可变列表。
     * </p>
     *
     * @param purposeType 用途类型
     * @return 候选模型名列表（不可变；未配置/不支持＝空清单，不返回 null）
     */
    default java.util.List<String> listModelNames(String purposeType) {
        return java.util.Collections.emptyList();
    }

    /**
     * 401 自愈钩子（一人一 Key，2026-12-23）：模型调用收到 HTTP 401 时由 Raw 三腿回调，
     * 业务侧可借此换发/重新同步该用户 Key 并返回新 Key（与 {@code staleApiKey} 不同即重试一次）。
     * <p>默认返回 null＝不支持自愈（行为与旧版逐字节一致：401 直接按请求侧错误抛出）。
     * 业务实现可抛异常表达"不可自愈的具体原因"（如用户已禁用/需到门户重生成）。</p>
     *
     * @param purposeType 用途（AGENT/VISION/...）
     * @param userId      用户 id（可空；Raw 腿当前传 null，业务实现可从线程上下文解析）
     * @param staleApiKey 刚被网关拒绝的 Key 明文（仅用于比对是否换新，实现不得记日志）
     * @return 新 Key 明文；null/与 staleApiKey 相同＝不重试
     */
    default String refreshApiKey(String purposeType, Long userId, String staleApiKey) {
        return null;
    }
}
