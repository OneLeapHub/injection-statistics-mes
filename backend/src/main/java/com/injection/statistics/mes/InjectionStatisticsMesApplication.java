package com.injection.statistics.mes;

import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableSchedulerLock(defaultLockAtMostFor = "PT10M", defaultLockAtLeastFor = "PT5S")
public class InjectionStatisticsMesApplication {
    public static void main(String[] args) {
        SpringApplication.run(InjectionStatisticsMesApplication.class, args);
    }
}