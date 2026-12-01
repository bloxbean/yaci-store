package com.bloxbean.cardano.yaci.store.common.util;

import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.client.RestTemplate;

import java.util.List;

/**
 * Spring Framework 7 gives a {@link RestTemplate} the Jackson 3 JSON converter when Jackson 3 is on the classpath.
 * Jackson 3 ignores Jackson 2 annotations such as {@code @JsonNaming(SnakeCaseStrategy)} on Yaci Store's domain
 * classes ({@code AddressUtxo}, {@code UtxoKey}, ...), so JSON exchanged with another Yaci Store would no longer map.
 * This puts Spring Framework's default Jackson 2 converter just before the Jackson 3 one, after the String
 * converter as {@code new RestTemplate()} had it with Spring Boot 3, so JSON is read and written as before.
 */
public final class Jackson2RestTemplate {
    private Jackson2RestTemplate() {
    }

    @SuppressWarnings("removal")
    public static RestTemplate useJackson2(RestTemplate restTemplate) {
        List<HttpMessageConverter<?>> converters = restTemplate.getMessageConverters();
        converters.removeIf(MappingJackson2HttpMessageConverter.class::isInstance);
        int index = 0;
        while (index < converters.size() && !(converters.get(index) instanceof JacksonJsonHttpMessageConverter)) {
            index++;
        }
        converters.add(index, new MappingJackson2HttpMessageConverter());
        return restTemplate;
    }
}
