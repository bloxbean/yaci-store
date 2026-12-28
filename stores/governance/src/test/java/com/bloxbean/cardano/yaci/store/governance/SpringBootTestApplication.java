package com.bloxbean.cardano.yaci.store.governance;

import com.bloxbean.cardano.yaci.store.client.governance.DummyProposalStateClientImpl;
import com.bloxbean.cardano.yaci.store.client.governance.ProposalStateClient;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import org.jooq.conf.RenderQuotedNames;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jooq.autoconfigure.DefaultConfigurationCustomizer;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class SpringBootTestApplication {
    @Bean
    public StoreProperties storeProperties() {
        return new StoreProperties();
    }

    @Bean
    public ProposalStateClient proposalStateClient() {
        return new DummyProposalStateClientImpl();
    }

    @Bean
    public DefaultConfigurationCustomizer jooqSettings() {
        return configuration -> configuration.settings().withRenderQuotedNames(RenderQuotedNames.NEVER);
    }
}
