package com.example.baseball.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient

// prod 전용. 크레덴셜은 DefaultCredentialsProvider → EC2 인스턴스 롤에서 자동 주입.
@Configuration
@Profile("prod")
class CloudWatchConfig {
    @Bean
    fun cloudWatchClient(): CloudWatchClient =
        CloudWatchClient.builder().region(Region.AP_NORTHEAST_2).build()
}
