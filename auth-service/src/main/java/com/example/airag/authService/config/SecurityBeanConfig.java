package com.example.airag.authService.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 只引入 spring-security-crypto 的 BCrypt，不引整个 Spring Security：
 * 认证在网关、授权在网关，本服务只是"账号库的写入口"，不需要过滤器链。
 */
@Configuration
public class SecurityBeanConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        // cost=10：单次 ~60ms，登录接口 5 次/秒以内完全够用；调到 12 会让慢机器上登录明显卡顿
        return new BCryptPasswordEncoder(10);
    }
}