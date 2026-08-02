package com.example.baseball.service

import com.example.baseball.domain.user.UserRepository
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum
import software.amazon.awssdk.services.cloudwatch.model.PutMetricDataRequest
import software.amazon.awssdk.services.cloudwatch.model.StandardUnit

// prod 전용. dev도 같은 EC2/같은 CloudWatch라 dev 유저수가 지표를 오염시키면 안 된다.
@Component
@Profile("prod")
class UserMetricPublisher(
    private val userRepository: UserRepository,
    private val cloudWatch: CloudWatchClient,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "0 5 0 * * *", zone = "Asia/Seoul")
    fun publishUserCount() {
        try {
            val total = userRepository.count()
            cloudWatch.putMetricData(
                PutMetricDataRequest.builder()
                    .namespace("Baseball/Users")
                    .metricData(
                        MetricDatum.builder()
                            .metricName("total")
                            .value(total.toDouble())
                            .unit(StandardUnit.COUNT)
                            .build(),
                    )
                    .build(),
            )
            log.info("evt=user_metric_publish total={}", total)
        } catch (e: Exception) {
            log.error("evt=user_metric_publish_failed", e)
        }
    }
}
