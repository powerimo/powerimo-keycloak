package org.powerimo.keycloak.provider.channels;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.AlreadyClosedException;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.ShutdownSignalException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class RabbitMqConnectionHolderTest {

    /** Fake connection: counts publishes, can be "dropped". */
    static class FakeConnection {
        volatile boolean open = true;
        volatile boolean failNextPublishWithDrop;
        /** TCP reset: publish fails while the client still reports the connection as open. */
        volatile boolean failNextPublishWithReset;
        /** Broker closes only the channel, e.g. missing exchange. */
        volatile boolean failNextPublishWithChannelError;
        volatile boolean aborted;
        volatile Integer abortTimeout;
        volatile Integer closeTimeout;
        final AtomicInteger published = new AtomicInteger();

        Connection proxy() {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class}, (p, m, args) -> {
                switch (m.getName()) {
                    case "isOpen": return open;
                    case "createChannel": return channel();
                    case "close": open = false; closeTimeout = args != null && args.length == 1 ? (Integer) args[0] : null; return null;
                    case "abort": open = false; aborted = true; abortTimeout = args != null && args.length == 1 ? (Integer) args[0] : null; return null;
                    case "getCloseReason": return null;
                    default: return null;
                }
            });
        }

        Channel channel() {
            return (Channel) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Channel.class}, (p, m, args) -> {
                if (m.getName().equals("basicPublish")) {
                    if (failNextPublishWithDrop) {
                        failNextPublishWithDrop = false;
                        open = false;
                        throw new AlreadyClosedException(new ShutdownSignalException(true, false, null, null));
                    }
                    if (failNextPublishWithReset) {
                        failNextPublishWithReset = false;
                        throw new java.net.SocketException("Connection reset");
                    }
                    if (failNextPublishWithChannelError) {
                        failNextPublishWithChannelError = false;
                        throw new AlreadyClosedException(new ShutdownSignalException(false, false, null, null));
                    }
                    published.incrementAndGet();
                }
                return null;
            });
        }
    }

    static class FakeConnectionFactory extends ConnectionFactory {
        final List<FakeConnection> created = new ArrayList<>();
        int attempts;
        boolean brokerDown;

        @Override
        public Connection newConnection(String connectionName) throws java.io.IOException {
            attempts++;
            if (brokerDown) {
                throw new java.net.ConnectException("Connection refused");
            }
            var c = new FakeConnection();
            created.add(c);
            return c.proxy();
        }
    }

    private static final AMQP.BasicProperties PROPS = new AMQP.BasicProperties();

    @Test
    void reusesOneConnectionForManyPublishes() throws Exception {
        var factory = new FakeConnectionFactory();
        var holder = new RabbitMqConnectionHolder(factory, "test");

        for (int i = 0; i < 100; i++) {
            holder.publish("ex", "rk", PROPS, new byte[0]);
        }

        assertEquals(1, factory.created.size());
        assertEquals(100, factory.created.get(0).published.get());
    }

    @Test
    void reconnectsWhenConnectionWasClosed() throws Exception {
        var factory = new FakeConnectionFactory();
        var holder = new RabbitMqConnectionHolder(factory, "test");

        holder.publish("ex", "rk", PROPS, new byte[0]);
        factory.created.get(0).open = false; // broker restart / network failure

        holder.publish("ex", "rk", PROPS, new byte[0]);

        assertEquals(2, factory.created.size());
        assertTrue(factory.created.get(0).aborted);
        assertEquals(1, factory.created.get(1).published.get());
    }

    @Test
    void retriesOnceWhenConnectionDropsDuringPublish() throws Exception {
        var factory = new FakeConnectionFactory();
        var holder = new RabbitMqConnectionHolder(factory, "test");

        holder.publish("ex", "rk", PROPS, new byte[0]);
        factory.created.get(0).failNextPublishWithDrop = true;

        holder.publish("ex", "rk", PROPS, new byte[0]);

        assertEquals(2, factory.created.size());
        assertEquals(1, factory.created.get(0).published.get());
        assertEquals(1, factory.created.get(1).published.get());
    }

    @Test
    void closeClosesConnectionAndRejectsFurtherPublishes() throws Exception {
        var factory = new FakeConnectionFactory();
        var holder = new RabbitMqConnectionHolder(factory, "test");

        holder.publish("ex", "rk", PROPS, new byte[0]);
        holder.close();

        assertFalse(factory.created.get(0).open);
        assertEquals(RabbitMqConnectionHolder.TIMEOUT_MS, factory.created.get(0).closeTimeout);
        assertThrows(IllegalStateException.class, () -> holder.publish("ex", "rk", PROPS, new byte[0]));
    }

    @Test
    void retriesWhenConnectionResetButStillReportedOpen() throws Exception {
        var factory = new FakeConnectionFactory();
        var holder = new RabbitMqConnectionHolder(factory, "test");

        holder.publish("ex", "rk", PROPS, new byte[0]);
        factory.created.get(0).failNextPublishWithReset = true;

        holder.publish("ex", "rk", PROPS, new byte[0]);

        assertEquals(2, factory.created.size());
        assertTrue(factory.created.get(0).aborted);
        assertEquals(RabbitMqConnectionHolder.ABORT_TIMEOUT_MS, factory.created.get(0).abortTimeout);
        assertEquals(1, factory.created.get(1).published.get());
    }

    @Test
    void doesNotReconnectOnChannelLevelError() throws Exception {
        var factory = new FakeConnectionFactory();
        var holder = new RabbitMqConnectionHolder(factory, "test");

        holder.publish("ex", "rk", PROPS, new byte[0]);
        factory.created.get(0).failNextPublishWithChannelError = true;

        assertThrows(AlreadyClosedException.class, () -> holder.publish("missing-exchange", "rk", PROPS, new byte[0]));
        assertEquals(1, factory.created.size());
        assertFalse(factory.created.get(0).aborted);
    }

    @Test
    void failsFastDuringBackoffAfterFailedConnect() throws Exception {
        var factory = new FakeConnectionFactory();
        var now = new AtomicLong(1_000_000);
        var holder = new RabbitMqConnectionHolder(factory, "test", now::get);
        factory.brokerDown = true;

        assertThrows(java.net.ConnectException.class, () -> holder.publish("ex", "rk", PROPS, new byte[0]));
        assertEquals(1, factory.attempts);

        // within the backoff window no new connection attempt is made
        now.addAndGet(RabbitMqConnectionHolder.RECONNECT_BACKOFF_MS - 1);
        assertThrows(java.io.IOException.class, () -> holder.publish("ex", "rk", PROPS, new byte[0]));
        assertEquals(1, factory.attempts);

        // after the window the broker is back and the publish succeeds
        factory.brokerDown = false;
        now.addAndGet(1);
        holder.publish("ex", "rk", PROPS, new byte[0]);
        assertEquals(2, factory.attempts);
        assertEquals(1, factory.created.get(0).published.get());
    }

    @Test
    void channelLevelErrorDetection() {
        assertTrue(RabbitMqConnectionHolder.isChannelLevelError(
                new AlreadyClosedException(new ShutdownSignalException(false, false, null, null))));
        assertTrue(RabbitMqConnectionHolder.isChannelLevelError(
                new java.io.IOException(new ShutdownSignalException(false, false, null, null))));
        assertFalse(RabbitMqConnectionHolder.isChannelLevelError(
                new AlreadyClosedException(new ShutdownSignalException(true, false, null, null))));
        assertFalse(RabbitMqConnectionHolder.isChannelLevelError(new java.net.SocketException("Connection reset")));
    }
}
