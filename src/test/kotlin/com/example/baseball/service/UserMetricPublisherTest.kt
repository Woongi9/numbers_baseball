package com.example.baseball.service

import com.example.baseball.domain.user.UserRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient
import software.amazon.awssdk.services.cloudwatch.model.PutMetricDataRequest
import software.amazon.awssdk.services.cloudwatch.model.PutMetricDataResponse
import kotlin.test.assertEquals

class UserMetricPublisherTest {

    @Test
    fun `유저 총수를 Baseball_Users total 지표로 푸시한다`() {
        val userRepository = mockk<UserRepository>()
        val cloudWatch = mockk<CloudWatchClient>()
        every { userRepository.count() } returns 152L

        val req = slot<PutMetricDataRequest>()
        every { cloudWatch.putMetricData(capture(req)) } returns
            PutMetricDataResponse.builder().build()

        UserMetricPublisher(userRepository, cloudWatch).publishUserCount()

        val datum = req.captured.metricData().single()
        assertEquals("Baseball/Users", req.captured.namespace())
        assertEquals("total", datum.metricName())
        assertEquals(152.0, datum.value())
    }

    @Test
    fun `푸시 실패해도 예외를 삼킨다`() {
        val userRepository = mockk<UserRepository>()
        val cloudWatch = mockk<CloudWatchClient>()
        every { userRepository.count() } returns 1L
        every { cloudWatch.putMetricData(any<PutMetricDataRequest>()) } throws
            RuntimeException("network down")

        // 예외가 밖으로 나오면 테스트 실패(스케줄 잡이 죽으면 안 됨)
        UserMetricPublisher(userRepository, cloudWatch).publishUserCount()

        verify(exactly = 1) { cloudWatch.putMetricData(any<PutMetricDataRequest>()) }
    }
}
