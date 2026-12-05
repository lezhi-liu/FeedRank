package com.feedrank.feedapi.common.web;

import com.feedrank.feedapi.user.DemoAuthInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Endpoints that need a caller. {@code /v1/videos/{id}} stays public: it is not user-specific. */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final DemoAuthInterceptor demoAuthInterceptor;

    public WebConfig(DemoAuthInterceptor demoAuthInterceptor) {
        this.demoAuthInterceptor = demoAuthInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(demoAuthInterceptor).addPathPatterns("/v1/feed");
    }
}
