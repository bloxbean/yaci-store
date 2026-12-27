package com.bloxbean.cardano.yaci.store.plugin.variables;

import com.bloxbean.cardano.yaci.store.plugin.api.VariableProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Factory class to manage variable providers.
 * It allows both automatic registration of variable providers and configuration via plugin YAML.
 */
@Component
@Slf4j
public class VariableProviderFactory {
    private List<VariableProvider> variableProviders;
    private List<VariableProvider> configuredVariableProviders;

    private volatile Map<String, Object> variables;

    public VariableProviderFactory(List<VariableProvider> variableProviders) {
        this.variableProviders = variableProviders;
    }

    public void setConfiguredVariableProviders(List<VariableProvider> configuredVariableProviders) {
        if (this.configuredVariableProviders != null) {
            throw new IllegalStateException("Configured variable providers are already set. Cannot set again.");
        }

        this.configuredVariableProviders = configuredVariableProviders;
    }

    public Map<String, Object> getVariables() {
        if (variables == null) {
            //Other threads must only see the map once it is complete. This takes no lock, as providers may look up beans
            //during startup. Threads that get here at the same time each build a complete map.
            Map<String, Object> allVariables = new ConcurrentHashMap<>();

            if (variableProviders != null) { // Variable providers automatically registered
                for (VariableProvider variableProvider : variableProviders) {
                    allVariables.putAll(variableProvider.getVariables());
                }
            }

            if (configuredVariableProviders != null) { // Variable providers configured via plugin yml
                for (VariableProvider variableProvider : configuredVariableProviders) {
                    allVariables.putAll(variableProvider.getVariables());
                }
            }

            variables = allVariables;
        }

        return variables;
    }
}
