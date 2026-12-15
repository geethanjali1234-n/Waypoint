package com.waypoint;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class BackendApplication {

    public static void main(String[] args) {
        // Fixed CST for local business dates and Mongo LocalDateTime conversions.
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Etc/GMT+6"));
        SpringApplication.run(BackendApplication.class, args);
    }

}
