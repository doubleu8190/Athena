package com.athena.llm.provider;

import com.athena.llm.enums.LlmProtocol;
import com.athena.web.DomainException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 供应商驱动注册中心：聚合全部 LlmProviderDriver Bean，提供稳定排序与精确查找。
 */
@Component
public class LlmProviderDriverRegistry {

    private static final List<String> PREFERRED_ORDER = List.of(
            StandardOpenAiDriver.DRIVER_KEY,
            StandardAnthropicDriver.DRIVER_KEY,
            OpenCodeGoDriver.DRIVER_KEY);

    private final Map<String, LlmProviderDriver> driversByKey;
    private final List<LlmProviderDriver> orderedDrivers;

    public LlmProviderDriverRegistry(List<LlmProviderDriver> drivers) {
        List<LlmProviderDriver> sorted = drivers != null
                ? drivers.stream().sorted(driverComparator()).toList()
                : List.of();
        Map<String, LlmProviderDriver> map = new LinkedHashMap<>();
        for (LlmProviderDriver driver : sorted) {
            if (driver != null && driver.key() != null && !driver.key().isBlank()) {
                map.put(driver.key().strip(), driver);
            }
        }
        this.driversByKey = Map.copyOf(map);
        this.orderedDrivers = List.copyOf(map.values());
    }

    public List<LlmProviderDriver> listAll() {
        return orderedDrivers;
    }

    public Optional<LlmProviderDriver> findByKey(String driverKey) {
        if (driverKey == null || driverKey.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(driversByKey.get(driverKey.strip()));
    }

    public LlmProviderDriver requireByKey(String driverKey) {
        return findByKey(driverKey)
                .orElseThrow(() -> new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_driver_invalid"));
    }

    public boolean supportsProtocol(String driverKey, LlmProtocol protocol) {
        if (protocol == null) {
            return false;
        }
        return findByKey(driverKey)
                .map(driver -> driver.supportedProtocols().contains(protocol))
                .orElse(false);
    }

    private static Comparator<LlmProviderDriver> driverComparator() {
        return Comparator
                .comparingInt((LlmProviderDriver d) -> {
                    int idx = PREFERRED_ORDER.indexOf(d.key());
                    return idx >= 0 ? idx : Integer.MAX_VALUE;
                })
                .thenComparing(LlmProviderDriver::key);
    }
}
