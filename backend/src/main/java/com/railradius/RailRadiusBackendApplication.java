package com.railradius;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
// The daily feed check, the alert mail and the counts' saves
@EnableScheduling
// The served summaries, the browser data files and the default search's timetable are built in the background
@EnableAsync
public class RailRadiusBackendApplication {

	public static void main(String[] args) {
		SpringApplication.run(RailRadiusBackendApplication.class, args);
	}

}
