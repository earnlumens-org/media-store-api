package org.earnlumens.mediastore;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.config.EnableMongoAuditing;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableMongoAuditing
@EnableAsync
public class MediaStoreApiApplication {

	public static void main(String[] args) {
		SpringApplication.run(MediaStoreApiApplication.class, args);
	}

	/**
	 * Background schedulers ({@code @Scheduled}) are on unless
	 * {@code mediastore.scheduling.enabled} is explicitly set to something other
	 * than {@code true}. Production does not define the property; the test
	 * profile sets it to {@code false} so context tests start no background work.
	 */
	@Configuration(proxyBeanMethods = false)
	@EnableScheduling
	@ConditionalOnProperty(name = "mediastore.scheduling.enabled", havingValue = "true", matchIfMissing = true)
	static class SchedulingConfig {
	}

}
