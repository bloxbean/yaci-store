package com.bloxbean.cardano.yaci.store.common.config;

import org.springframework.context.ApplicationContext;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.web.servlet.config.annotation.CorsRegistration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * MVC configuration shared by the {@code @EnableWebMvc} applications: JSON with Jackson 2 (see {@link Jackson2WebMvc})
 * and CORS for {@code /api/**}.
 */
public abstract class Jackson2WebMvcConfigurer implements WebMvcConfigurer {
    private final ApplicationContext applicationContext;

    protected Jackson2WebMvcConfigurer(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    @Override
    public void configureMessageConverters(HttpMessageConverters.ServerBuilder builder) {
        //JSON with Jackson 2 as before Spring Boot 4 (@EnableWebMvc: Spring Boot's converter settings do not apply)
        Jackson2WebMvc.useJackson2(builder, applicationContext);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        apiCorsMapping(registry);
    }

    protected CorsRegistration apiCorsMapping(CorsRegistry registry) {
        return registry.addMapping("/api/**")
                .allowedOriginPatterns("*")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "PATCH")
                .allowCredentials(true).maxAge(3600);
    }
}
