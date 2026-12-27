package org.earnlumens.mediastore.infrastructure.config;

import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.ResolvableType;
import org.springframework.http.MediaType;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.util.MultiValueMap;

/**
 * Keeps JSON as the only body accepted by the routes that declare {@code @RequestBody Map}.
 *
 * <p>Since Spring Framework 7.1 the default form converter also reads a plain {@code Map}, so
 * those routes would take the fields of an {@code application/x-www-form-urlencoded} body, all
 * of them as strings, where they used to answer 415. The converter goes back to reading only
 * {@code MultiValueMap}, which no controller declares.
 */
@Configuration
public class JsonBodyConfig {

    @Bean
    public ServerHttpMessageConvertersCustomizer formBodiesOnlyAsMultiValueMap() {
        return converters -> converters.withFormConverter(new FormHttpMessageConverter() {
            @Override
            public boolean canRead(ResolvableType type, MediaType mediaType) {
                return MultiValueMap.class.isAssignableFrom(type.toClass()) && super.canRead(type, mediaType);
            }
        });
    }
}
