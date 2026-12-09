package com.nexusai.common;

/**
 * 会话用户提供器扩展接口。
 *
 * <p>单机模式由默认 Bean 返回 {@value #DEFAULT_USER}；多用户宿主（如江山农污）
 * 注册自定义 {@code SessionUserProvider} Bean 覆盖默认实现，返回当前登录用户的稳定标识。
 */
@FunctionalInterface
public interface SessionUserProvider {

    /** 单机默认用户标识。 */
    String DEFAULT_USER = "default";

    /**
     * 获取当前请求/会话归属的用户稳定标识。
     *
     * @return 非空用户标识（单机默认 {@value #DEFAULT_USER}）
     */
    String getUser();
}
