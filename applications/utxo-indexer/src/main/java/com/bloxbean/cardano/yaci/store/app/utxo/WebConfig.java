package com.bloxbean.cardano.yaci.store.app.utxo;

import com.bloxbean.cardano.yaci.store.common.config.Jackson2WebMvcConfigurer;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

@Configuration
@EnableWebMvc
public class WebConfig extends Jackson2WebMvcConfigurer {

    public WebConfig(ApplicationContext applicationContext) {
        super(applicationContext);
    }
}
