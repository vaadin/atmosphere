/*
 * Copyright 2018 Jason Burgess
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package org.atmosphere.container.version;

import org.atmosphere.cache.BroadcastMessage;
import org.atmosphere.container.BlockingIOCometSupport;
import org.atmosphere.cpr.AsyncIOInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.BroadcastFilter;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.BroadcasterCache;
import org.atmosphere.cpr.DefaultBroadcaster;
import org.atmosphere.cpr.DefaultBroadcasterFactory;
import org.atmosphere.util.ExecutorsFactory;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import jakarta.websocket.RemoteEndpoint;
import jakarta.websocket.SendHandler;
import jakarta.websocket.SendResult;
import jakarta.websocket.Session;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;

import org.atmosphere.cpr.AtmosphereFramework;

public class JSR356WebSocketTest {

    private JSR356WebSocket webSocket;
    private Session session;
    private RemoteEndpoint.Async asyncRemoteEndpoint;
    private AtmosphereConfig config;

    @BeforeMethod
    public void setUp() throws Exception {
        session = mock(Session.class);
        asyncRemoteEndpoint = mock(RemoteEndpoint.Async.class);
        when(session.getAsyncRemote()).thenReturn(asyncRemoteEndpoint);
        config = new AtmosphereFramework().getAtmosphereConfig();
        webSocket = new JSR356WebSocket(session, config) {
            @Override
            public boolean isOpen() {
                return true;
            }
        };
    }

    @AfterMethod
    public void tearDown() {
        if (config.getBroadcasterFactory() != null) {
            config.getBroadcasterFactory().destroy();
        }
        ExecutorsFactory.reset(config);
    }

    @Test(timeOut = 1000)
    public void test_semaphore_is_released_in_case_of_successful_write() throws Exception {
        mockWriteResult(new SendResult());

        webSocket.write("Hello");
        webSocket.write("Hello");

        verify(asyncRemoteEndpoint, times(2)).sendText(eq("Hello"), any(SendHandler.class));
    }

    @Test(timeOut = 1000)
    public void test_semaphore_is_released_in_case_of_failing_write() throws Exception {
        mockWriteResult(new SendResult(new RuntimeException("Fails")));

        webSocket.write("Hello");
        webSocket.write("Hello");

        verify(asyncRemoteEndpoint, times(2)).sendText(eq("Hello"), any(SendHandler.class));
    }

    @Test(timeOut = 1000)
    public void test_semaphore_is_released_in_case_of_NPE_in_getAsyncRemote() throws Exception {
        when(session.getAsyncRemote()).thenThrow(new NullPointerException()).thenReturn(asyncRemoteEndpoint);
        webSocket.write("Hello1");
        webSocket.write("Hello2");

        verify(asyncRemoteEndpoint).sendText(eq("Hello2"), any(SendHandler.class));
    }

    @Test(timeOut = 1000, expectedExceptions = RuntimeException.class)
    public void test_semaphore_is_released_in_case_of_ERROR_in_getAsyncRemote() throws Exception {
        when(session.getAsyncRemote()).thenThrow(new Error("Unexpected error")).thenReturn(asyncRemoteEndpoint);
        webSocket.write("Hello1");
        webSocket.write("Hello2");

        verify(asyncRemoteEndpoint).sendText(eq("Hello2"), any(SendHandler.class));
    }

    @Test(timeOut = 1000, expectedExceptions = RuntimeException.class)
    public void test_semaphore_is_released_in_case_of_RuntimeException_in_getAsyncRemote() throws Exception {
        when(session.getAsyncRemote()).thenThrow(new IllegalArgumentException("Invalid argument")).thenReturn(asyncRemoteEndpoint);
        webSocket.write("Hello1");
        webSocket.write("Hello2");

        verify(asyncRemoteEndpoint).sendText(eq("Hello2"), any(SendHandler.class));
    }

    @Test(timeOut = 5000)
    public void failed_write_of_a_broadcast_caches_the_broadcast_message_once() throws Exception {
        failSends();
        BroadcasterCache cache = mock(BroadcasterCache.class);
        Broadcaster broadcaster = broadcasterWritingTwiceToWebSocket(cache);
        AtmosphereResource resource = addResource(broadcaster);

        broadcaster.broadcast("Hello", resource).get();

        verify(asyncRemoteEndpoint, times(2)).sendText(eq("15|filtered(Hello)"), any(SendHandler.class));
        // Once before the delivery, as for every broadcast, and once for the failed sends
        assertEquals(cachedMessages(cache, broadcaster, resource, 2), Arrays.asList("Hello", "Hello"));
    }

    @Test(timeOut = 5000)
    public void failed_binary_write_of_a_broadcast_caches_the_broadcast_message_once() throws Exception {
        failSends();
        webSocket.binaryWrite(true);
        BroadcasterCache cache = mock(BroadcasterCache.class);
        Broadcaster broadcaster = broadcasterWritingTwiceToWebSocket(cache);
        AtmosphereResource resource = addResource(broadcaster);

        broadcaster.broadcast("Hello", resource).get();

        verify(asyncRemoteEndpoint, times(2)).sendBinary(
                eq(ByteBuffer.wrap("15|filtered(Hello)".getBytes(StandardCharsets.UTF_8))), any(SendHandler.class));
        assertEquals(cachedMessages(cache, broadcaster, resource, 2), Arrays.asList("Hello", "Hello"));
    }

    @Test(timeOut = 5000)
    public void failed_write_of_a_cached_message_caches_it_again_once() throws Exception {
        failSends();
        BroadcasterCache cache = mock(BroadcasterCache.class);
        Broadcaster broadcaster = broadcasterWritingTwiceToWebSocket(cache);
        when(cache.retrieveFromCache(eq(broadcaster.getID()), eq("uuid"))).thenReturn(new ArrayList<>(Arrays.asList("Hello")));

        AtmosphereResource resource = addResource(broadcaster);

        verify(asyncRemoteEndpoint, times(2)).sendText(eq("15|filtered(Hello)"), any(SendHandler.class));
        assertEquals(cachedMessages(cache, broadcaster, resource, 1), Arrays.asList("Hello"));
    }

    @Test(timeOut = 1000)
    public void failed_write_outside_a_broadcast_is_not_cached() throws Exception {
        failSends();
        BroadcasterCache cache = mock(BroadcasterCache.class);
        addResource(broadcasterWritingTwiceToWebSocket(cache));

        webSocket.write("Hello");

        verify(asyncRemoteEndpoint).sendText(eq("Hello"), any(SendHandler.class));
        verify(cache, never()).addToCache(anyString(), anyString(), any(BroadcastMessage.class));
    }

    /**
     * A broadcaster whose handler writes each message twice to the WebSocket, through a filter and an interceptor that
     * frames messages the way TrackMessageSizeInterceptor does.
     */
    private Broadcaster broadcasterWritingTwiceToWebSocket(BroadcasterCache cache) {
        DefaultBroadcasterFactory factory = new DefaultBroadcasterFactory(DefaultBroadcaster.class, "NEVER", config);
        config.framework().setBroadcasterFactory(factory);
        Broadcaster broadcaster = factory.get(DefaultBroadcaster.class, "test");
        broadcaster.getBroadcasterConfig().setBroadcasterCache(cache);
        broadcaster.getBroadcasterConfig().addFilter(new BroadcastFilter() {
            @Override
            public BroadcastAction filter(String broadcasterId, Object originalMessage, Object message) {
                return new BroadcastAction(message instanceof String ? "filtered(" + message + ")" : message);
            }
        });
        webSocket.interceptor(new AsyncIOInterceptorAdapter() {
            @Override
            public byte[] transformPayload(AtmosphereResponse response, byte[] responseDraft, byte[] data) {
                String text = new String(responseDraft, StandardCharsets.UTF_8);
                return (text.length() + "|" + text).getBytes(StandardCharsets.UTF_8);
            }
        });
        return broadcaster;
    }

    private AtmosphereResource addResource(Broadcaster broadcaster) {
        AtmosphereResponse response = AtmosphereResponseImpl.newInstance();
        response.setCharacterEncoding("UTF-8");
        AtmosphereRequestImpl request = mock(AtmosphereRequestImpl.class);
        AtmosphereResource resource = new AtmosphereResourceImpl(config, broadcaster, request, response,
                mock(BlockingIOCometSupport.class), new AtmosphereHandler() {
            @Override
            public void onRequest(AtmosphereResource r) {
            }

            @Override
            public void onStateChange(AtmosphereResourceEvent event) throws IOException {
                Object message = event.getMessage();
                for (Object m : message instanceof List ? (List<?>) message : Arrays.asList(message)) {
                    webSocket.write(event.getResource().getResponse(), (String) m);
                    webSocket.write(event.getResource().getResponse(), (String) m);
                }
            }

            @Override
            public void destroy() {
            }
        }) {
            @Override
            public String uuid() {
                return "uuid";
            }
        };
        webSocket.resource(resource);
        broadcaster.addAtmosphereResource(resource);
        return resource;
    }

    private List<Object> cachedMessages(BroadcasterCache cache, Broadcaster broadcaster, AtmosphereResource resource, int count) {
        ArgumentCaptor<BroadcastMessage> message = ArgumentCaptor.forClass(BroadcastMessage.class);
        verify(cache, times(count)).addToCache(eq(broadcaster.getID()), eq(resource.uuid()), message.capture());
        List<Object> messages = new ArrayList<>();
        for (BroadcastMessage m : message.getAllValues()) {
            messages.add(m.message());
        }
        return messages;
    }

    /**
     * Makes every send fail before it returns, so the counts are exact once the write is done.
     */
    private void failSends() {
        Answer<Void> fail = invocation -> {
            invocation.getArgument(1, SendHandler.class).onResult(new SendResult(new RuntimeException("Fails")));
            return null;
        };
        doAnswer(fail).when(asyncRemoteEndpoint).sendText(anyString(), any(SendHandler.class));
        doAnswer(fail).when(asyncRemoteEndpoint).sendBinary(any(ByteBuffer.class), any(SendHandler.class));
    }

    private void mockWriteResult(final SendResult sendResult) {
        doAnswer(new Answer<Void>() {
            @Override
            public Void answer(final InvocationOnMock invocationOnMock) throws Throwable {
                new Thread() {
                    @Override
                    public void run() {
                        ((SendHandler) invocationOnMock.getArguments()[1]).onResult(sendResult);
                    }
                }.start();
                return null;
            }
        }).when(asyncRemoteEndpoint).sendText(anyString(), any(SendHandler.class));
    }

}