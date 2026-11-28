package com.railradius.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** The threads that parse the GTFS zips of a load from the files, a few feeds at a time (#137). */
@Configuration
public class GtfsParseConfig {

    @Bean
    ThreadPoolTaskExecutor gtfsParseExecutor(@Value("${railradius.gtfs.parse-threads:4}") int parseThreads) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(parseThreads);
        executor.setMaxPoolSize(parseThreads);
        executor.setThreadNamePrefix("gtfs-parse-");
        // Idle between loads, which are rare
        executor.setAllowCoreThreadTimeOut(true);
        return executor;
    }
}
