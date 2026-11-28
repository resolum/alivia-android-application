package com.resolum.alivia.features.tracking

import com.resolum.alivia.features.shared.data.datasources.datastore.SessionTokenStore
import com.resolum.alivia.features.shared.data.datasources.datastore.StoredSession
import com.resolum.alivia.features.shared.data.datasources.remote.NetworkResult
import com.resolum.alivia.features.tracking.data.datasources.remote.HomeEventsSocket
import com.resolum.alivia.features.tracking.data.datasources.remote.services.HistoryEventDto
import com.resolum.alivia.features.tracking.data.datasources.remote.services.HomeHistoryService
import com.resolum.alivia.features.tracking.data.datasources.remote.services.HomeStatusDto
import com.resolum.alivia.features.tracking.data.datasources.remote.services.RecentEventsDto
import com.resolum.alivia.features.tracking.data.repositories.HomeHistoryRepositoryImpl
import com.resolum.alivia.features.tracking.domain.models.HistoryDevice
import com.resolum.alivia.features.tracking.domain.models.HistoryEvent
import com.resolum.alivia.features.tracking.domain.models.LiveHistoryMessage
import com.resolum.alivia.features.tracking.domain.repositories.HomeHistoryRepository
import com.resolum.alivia.features.tracking.domain.usecases.FollowHomeHistoryUseCase
import com.resolum.alivia.features.tracking.domain.usecases.GetHistoryDevicesUseCase
import com.resolum.alivia.features.tracking.domain.usecases.GetHomeHistoryUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class HomeHistoryIntegrationTest {
    private val tokens = object : SessionTokenStore {
        override val accessToken = "access-token"
        override val session: StoredSession? = null
        override suspend fun restore(): StoredSession? = null
        override suspend fun save(session: StoredSession) = Unit
        override suspend fun clear() = Unit
    }

    @Test
    fun websocket_authenticates_ignores_noise_and_emits_events() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("pong")
                webSocket.send("not-json")
                webSocket.send("{\"kind\":\"connected\",\"personId\":8}")
                webSocket.close(1000, null)
            }
        }))
        server.start()
        try {
            val message = HomeEventsSocket(server.url("/").toString(), tokens, OkHttpClient()).messages(8).first()
            assertEquals("connected", message.kind)
            val request = server.takeRequest()
            assertEquals("Bearer access-token", request.getHeader("Authorization"))
            assertEquals("/ws/v1/assisted-persons/8/events", request.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun repository_maps_recent_events_and_devices() = runBlocking {
        val service = object : HomeHistoryService {
            override suspend fun recent(personId: Long, limit: Int) = RecentEventsDto(personId, listOf(
                HistoryEventDto("e1", "COMMAND_RESULT", result = "SUCCESS", deviceId = 4, occurredAt = "2026-11-27T15:00:00Z"),
                HistoryEventDto(type = "INVALID"),
            ))
            override suspend fun status(personId: Long) = HomeStatusDto(listOf(
                HomeStatusDto.DeviceStatusDto(4, "  Puerta  ", "DOOR"),
                HomeStatusDto.DeviceStatusDto(5, "", "LIGHT"),
                HomeStatusDto.DeviceStatusDto(null, "Invalid", "LIGHT"),
            ))
        }
        val repository = HomeHistoryRepositoryImpl(service, HomeEventsSocket("http://localhost", tokens))
        val recent = repository.recent(8, 20) as NetworkResult.Success
        val devices = repository.devices(8) as NetworkResult.Success
        assertEquals(listOf("e1"), recent.data.map { it.id })
        assertEquals(listOf("Puerta", "Dispositivo"), devices.data.map { it.alias })
    }

    @Test
    fun use_cases_delegate_and_live_messages_are_mapped() = runBlocking {
        val event = HistoryEvent("e1", "COMMAND_RESULT", null, "SUCCESS", "ON", 4, Instant.EPOCH, null, null, null)
        val repository = object : HomeHistoryRepository {
            override suspend fun recent(personId: Long, limit: Int) = NetworkResult.Success(listOf(event))
            override suspend fun devices(personId: Long) = NetworkResult.Success(listOf(HistoryDevice(4, "Luz", "LIGHT")))
            override fun live(personId: Long): Flow<LiveHistoryMessage> = flowOf(LiveHistoryMessage.Event(event))
        }
        assertEquals(1, ((GetHomeHistoryUseCase(repository)(8) as NetworkResult.Success).data).size)
        assertEquals(1, ((GetHistoryDevicesUseCase(repository)(8) as NetworkResult.Success).data).size)
        assertTrue(FollowHomeHistoryUseCase(repository)(8).first() is LiveHistoryMessage.Event)
    }
}
