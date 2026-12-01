package com.bloxbean.cardano.yaci.store.app;

import com.bloxbean.cardano.yaci.store.analytics.query.controller.AnalyticsQueryController;
import com.bloxbean.cardano.yaci.store.common.config.Jackson2WebMvcConfigurer;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

@Configuration
@EnableWebMvc
public class WebConfig extends Jackson2WebMvcConfigurer {

    public WebConfig(ApplicationContext applicationContext) {
        super(applicationContext);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        // Non-safelisted response headers are invisible to cross-origin browser clients
        // unless exposed explicitly (a wildcard is ignored with allowCredentials=true).
        apiCorsMapping(registry)
                .exposedHeaders(AnalyticsQueryController.ROW_LIMIT_HEADER, AnalyticsQueryController.TRUNCATED_HEADER);
    }
}
