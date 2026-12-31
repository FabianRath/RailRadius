package com.railradius.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** The thread that builds the landscape's files after a load (#464), beside visitors' searches. */
@Configuration
public class LandscapeConfig {

    @Bean
    ThreadPoolTaskExecutor landscapeExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setThreadNamePrefix("landscape-");
        executor.setThreadPriority(Thread.MIN_PRIORITY);
        executor.setDaemon(true);
        // Idle between loads, which are rare
        executor.setAllowCoreThreadTimeOut(true);
        return executor;
    }
}
