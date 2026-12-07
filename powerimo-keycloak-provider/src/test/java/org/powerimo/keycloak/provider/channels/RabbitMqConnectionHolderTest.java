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

import static org.junit.jupiter.api.Assertions.*;

class RabbitMqConnectionHolderTest {

    /** Fake connection: counts publishes, can be "dropped". */
    static class FakeConnection {
        volatile boolean open = true;
        volatile boolean failNextPublishWithDrop;
        volatile boolean aborted;
        final AtomicInteger published = new AtomicInteger();

        Connection proxy() {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class}, (p, m, args) -> {
                switch (m.getName()) {
                    case "isOpen": return open;
                    case "createChannel": return channel();
                    case "close": open = false; return null;
                    case "abort": open = false; aborted = true; return null;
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
                    published.incrementAndGet();
                }
                return null;
            });
        }
    }

    static class FakeConnectionFactory extends ConnectionFactory {
        final List<FakeConnection> created = new ArrayList<>();

        @Override
        public Connection newConnection(String connectionName) {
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
        assertThrows(IllegalStateException.class, () -> holder.publish("ex", "rk", PROPS, new byte[0]));
    }
}
