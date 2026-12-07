package org.powerimo.keycloak.provider.channels;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.ShutdownSignalException;
import org.jboss.logging.Logger;
import org.powerimo.keycloak.provider.KcListenerFactory;
import org.powerimo.keycloak.provider.config.ChannelConfig;

import java.io.IOException;
import java.net.URISyntaxException;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.TimeoutException;

/**
 * Holds one long-lived AMQP connection for a configured channel.
 * <p>
 * The holder is created once by {@link KcListenerFactory} and shared by all Keycloak sessions.
 * The connection is opened lazily on the first publish. Reconnection on connection loss:
 * <ul>
 *   <li>a connection that is no longer open (broker restart, network failure, heartbeat timeout)
 *       is detected on the next publish and replaced with a new one;</li>
 *   <li>if a publish fails because the connection dropped in the middle of it, the broken
 *       connection is discarded and the publish is retried once on a fresh connection.</li>
 * </ul>
 * {@link Connection} is thread-safe; AMQP {@link Channel}s are not, so a short-lived channel
 * is opened for every publish (cheap, no new TCP connection).
 */
public class RabbitMqConnectionHolder implements AutoCloseable {
    private static final Logger log = Logger.getLogger(RabbitMqConnectionHolder.class);

    private final ConnectionFactory connectionFactory;
    private final String connectionName;
    private volatile Connection connection;
    private volatile boolean closed;

    public RabbitMqConnectionHolder(ChannelConfig config) throws URISyntaxException, NoSuchAlgorithmException, KeyManagementException {
        this(createConnectionFactory(config), KcListenerFactory.SPI_ID + "-" + config.getId());
    }

    RabbitMqConnectionHolder(ConnectionFactory connectionFactory, String connectionName) {
        this.connectionFactory = connectionFactory;
        this.connectionName = connectionName;
    }

    private static ConnectionFactory createConnectionFactory(ChannelConfig config) throws URISyntaxException, NoSuchAlgorithmException, KeyManagementException {
        var factory = new ConnectionFactory();
        factory.setUri(config.getUrl());
        if (config.getUser() != null) {
            factory.setUsername(config.getUser());
        }
        if (config.getPassword() != null) {
            factory.setPassword(config.getPassword());
        }
        // Reconnection is handled by getConnection(): a closed connection is replaced on the next publish.
        // The built-in recovery would keep a second, recovering connection alive in parallel.
        factory.setAutomaticRecoveryEnabled(false);
        // detect dead TCP connections (e.g. dropped by a firewall) instead of waiting for the OS timeout
        factory.setRequestedHeartbeat(30);
        factory.setConnectionTimeout(10_000);
        return factory;
    }

    public void publish(String exchange, String routingKey, AMQP.BasicProperties properties, byte[] body) throws IOException, TimeoutException {
        var current = getConnection();
        try {
            publishOn(current, exchange, routingKey, properties, body);
        } catch (IOException | ShutdownSignalException ex) {
            if (current.isOpen()) {
                // the connection is alive, so the failure is not a dropped connection (e.g. missing exchange)
                throw ex;
            }
            log.warnf("AMQP connection %s dropped during publish (%s); reconnecting and retrying once", connectionName, ex.getMessage());
            invalidate(current);
            publishOn(getConnection(), exchange, routingKey, properties, body);
        }
    }

    private static void publishOn(Connection connection, String exchange, String routingKey, AMQP.BasicProperties properties, byte[] body) throws IOException, TimeoutException {
        try (Channel channel = connection.createChannel()) {
            channel.basicPublish(exchange, routingKey, properties, body);
        }
    }

    private synchronized void invalidate(Connection broken) {
        if (connection == broken) {
            connection = null;
        }
        abortQuietly(broken);
    }

    Connection getConnection() throws IOException, TimeoutException {
        var current = connection;
        if (current != null && current.isOpen()) {
            return current;
        }
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("Connection holder " + connectionName + " is closed");
            }
            current = connection;
            if (current == null || !current.isOpen()) {
                if (current != null) {
                    log.warnf("AMQP connection %s was closed (%s); reconnecting", connectionName, current.getCloseReason());
                    abortQuietly(current);
                }
                current = connectionFactory.newConnection(connectionName);
                connection = current;
                log.infof("AMQP connection %s opened", connectionName);
            }
            return current;
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        var current = connection;
        connection = null;
        if (current != null) {
            try {
                current.close();
                log.infof("AMQP connection %s closed", connectionName);
            } catch (Exception ex) {
                log.warnf(ex, "Failed to close AMQP connection %s", connectionName);
                abortQuietly(current);
            }
        }
    }

    private static void abortQuietly(Connection connection) {
        try {
            connection.abort();
        } catch (Exception ignored) {
            // nothing to do
        }
    }
}
