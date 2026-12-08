package com.my.tutipal_back.livekit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.util.MultiValueMap;
import org.springframework.web.util.UriComponentsBuilder;

import com.my.tutipal_back.livekit.dto.ScreenShareDtos.JoinInfo;

/**
 * PT-59 bypass attempt on the relay: whatever the client puts in the query (its own or another room's LiveKit JWT,
 * a room name, an identity, extra grants), the upstream request carries only the allow-listed SDK parameters and the
 * JWT that Spring minted for the approved access.
 */
class LiveKitProxyUpstreamUriTest {

    private final LiveKitAccess access = mock(LiveKitAccess.class);
    private final LiveKitProxy proxy = new LiveKitProxy(access, mock(LiveKitAdmin.class), "http://livekit:7880");
    private final LiveKitAccess.Access approved = new LiveKitAccess.Access(3L, false, 200L, "s", null, Long.MAX_VALUE);

    @AfterEach
    void stop() {
        proxy.shutdown();
    }

    @Test
    void clientSuppliedTokenRoomAndGrantsAreDroppedAndOnlyTheServerJwtIsSent() {
        when(access.upstream(approved)).thenReturn(new JoinInfo("/livekit", "server.minted.jwt", "session-200-class", "u3"));
        URI client = URI.create("https://app.example/livekit/key/rtc?access_token=forged.other.room"
                + "&room=session-999-class&identity=u1&canPublishData=true&roomAdmin=true&sdk=js&version=2.9.0&reconnect=1");

        URI socket = proxy.upstreamUri(client, approved, true, false);
        URI validate = proxy.upstreamUri(client, approved, false, true);

        assertThat(socket.getScheme()).isEqualTo("ws");
        assertThat(socket.getHost()).isEqualTo("livekit");
        assertThat(socket.getPath()).isEqualTo("/rtc");
        assertThat(validate.getScheme()).isEqualTo("http");
        assertThat(validate.getPath()).isEqualTo("/rtc/validate");
        for (URI upstream : new URI[] {socket, validate}) {
            MultiValueMap<String, String> query = UriComponentsBuilder.fromUri(upstream).build().getQueryParams();
            assertThat(query.get("access_token")).containsExactly("server.minted.jwt");
            assertThat(query.keySet()).containsExactlyInAnyOrder("access_token", "sdk", "version", "reconnect");
        }
    }
}
