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
import java.util.function.LongSupplier;

/**
 * Holds one long-lived AMQP connection for a configured channel.
 * <p>
 * The holder is created once by {@link KcListenerFactory} and shared by all Keycloak sessions.
 * The connection is opened lazily on the first publish. Reconnection on connection loss:
 * <ul>
 *   <li>a connection that is no longer open (broker restart, network failure, heartbeat timeout)
 *       is detected on the next publish and replaced with a new one;</li>
 *   <li>if a publish fails with any connection-level error (dropped or reset connection, RPC timeout),
 *       the connection is discarded and the publish is retried once on a fresh connection.
 *       Channel-level errors (e.g. a missing exchange) are not retried;</li>
 *   <li>if opening a connection fails, further attempts are suppressed for {@link #RECONNECT_BACKOFF_MS}
 *       and publishes fail fast, so Keycloak request threads are not blocked by an unreachable broker.</li>
 * </ul>
 * All network waits are bounded (see {@link #TIMEOUT_MS}) because publishing runs in the Keycloak request thread.
 * {@link Connection} is thread-safe; AMQP {@link Channel}s are not, so a short-lived channel
 * is opened for every publish (cheap, no new TCP connection).
 */
public class RabbitMqConnectionHolder implements AutoCloseable {
    private static final Logger log = Logger.getLogger(RabbitMqConnectionHolder.class);

    /** Connect, handshake and channel RPC timeout. */
    static final int TIMEOUT_MS = 5_000;
    /** Heartbeat interval; a silently dead TCP connection is detected after about two intervals. */
    static final int HEARTBEAT_SECONDS = 10;
    /** Pause after a failed connection attempt before the next one. */
    static final long RECONNECT_BACKOFF_MS = 5_000;

    private final ConnectionFactory connectionFactory;
    private final String connectionName;
    private final LongSupplier clock;
    private volatile Connection connection;
    private volatile boolean closed;
    private volatile long reconnectNotBefore;

    public RabbitMqConnectionHolder(ChannelConfig config) throws URISyntaxException, NoSuchAlgorithmException, KeyManagementException {
        this(createConnectionFactory(config), KcListenerFactory.SPI_ID + "-" + config.getId());
    }

    RabbitMqConnectionHolder(ConnectionFactory connectionFactory, String connectionName) {
        this(connectionFactory, connectionName, System::currentTimeMillis);
    }

    RabbitMqConnectionHolder(ConnectionFactory connectionFactory, String connectionName, LongSupplier clock) {
        this.connectionFactory = connectionFactory;
        this.connectionName = connectionName;
        this.clock = clock;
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
        // bound every network wait: publishing runs in the Keycloak request thread
        factory.setRequestedHeartbeat(HEARTBEAT_SECONDS);
        factory.setConnectionTimeout(TIMEOUT_MS);
        factory.setHandshakeTimeout(TIMEOUT_MS);
        factory.setChannelRpcTimeout(TIMEOUT_MS);
        factory.setShutdownTimeout(TIMEOUT_MS);
        return factory;
    }

    public void publish(String exchange, String routingKey, AMQP.BasicProperties properties, byte[] body) throws IOException, TimeoutException {
        var current = getConnection();
        try {
            publishOn(current, exchange, routingKey, properties, body);
        } catch (IOException | ShutdownSignalException | TimeoutException ex) {
            if (isChannelLevelError(ex)) {
                // the broker closed only the channel (e.g. missing exchange): reconnecting would not help
                throw ex;
            }
            // Do not rely on current.isOpen(): right after a TCP reset the client may still report the connection as open.
            log.warnf("AMQP connection %s failed during publish (%s); reconnecting and retrying once", connectionName, ex.getMessage());
            invalidate(current);
            publishOn(getConnection(), exchange, routingKey, properties, body);
        }
    }

    private static void publishOn(Connection connection, String exchange, String routingKey, AMQP.BasicProperties properties, byte[] body) throws IOException, TimeoutException {
        try (Channel channel = connection.createChannel()) {
            channel.basicPublish(exchange, routingKey, properties, body);
        }
    }

    /**
     * A channel-level shutdown (soft error) closes only the AMQP channel; a connection-level one (hard error),
     * an I/O error or a timeout means the connection is unusable.
     */
    static boolean isChannelLevelError(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof ShutdownSignalException sse) {
                return !sse.isHardError();
            }
        }
        return false;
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
                var now = clock.getAsLong();
                if (now < reconnectNotBefore) {
                    throw new IOException("AMQP connection " + connectionName + " is unavailable; next reconnect attempt in "
                            + (reconnectNotBefore - now) + " ms");
                }
                try {
                    current = connectionFactory.newConnection(connectionName);
                } catch (IOException | TimeoutException | RuntimeException ex) {
                    reconnectNotBefore = clock.getAsLong() + RECONNECT_BACKOFF_MS;
                    connection = null;
                    log.warnf("Failed to open AMQP connection %s (%s); next attempt in %d ms", connectionName, ex.getMessage(), RECONNECT_BACKOFF_MS);
                    throw ex;
                }
                reconnectNotBefore = 0;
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
                // bounded: on Keycloak shutdown an unresponsive broker must not hang the server
                current.close(TIMEOUT_MS);
                log.infof("AMQP connection %s closed", connectionName);
            } catch (Exception ex) {
                log.warnf(ex, "Failed to close AMQP connection %s", connectionName);
                abortQuietly(current);
            }
        }
    }

    /** Abort timeout. The connection is already broken: do not wait for the broker to confirm. */
    static final int ABORT_TIMEOUT_MS = 1;

    private static void abortQuietly(Connection connection) {
        try {
            // abort() without a timeout waits for the broker's close-ok; on a stalled network that took ~17 s
            // while holding the holder's lock, blocking every other publishing thread
            connection.abort(ABORT_TIMEOUT_MS);
        } catch (Exception ignored) {
            // nothing to do
        }
    }
}
