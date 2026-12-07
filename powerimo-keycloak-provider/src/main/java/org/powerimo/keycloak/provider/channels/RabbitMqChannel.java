package org.powerimo.keycloak.provider.channels;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.rabbitmq.client.AMQP;
import org.jboss.logging.Logger;
import org.keycloak.events.Event;
import org.keycloak.events.admin.AdminEvent;
import org.powerimo.keycloak.KcConst;
import org.powerimo.keycloak.MessageSerializer;
import org.powerimo.keycloak.converters.DefaultJsonSerializer;
import org.powerimo.keycloak.provider.KcListener;
import org.powerimo.keycloak.provider.KcListenerFactory;
import org.powerimo.keycloak.provider.PowerimoKeycloakProviderException;
import org.powerimo.keycloak.provider.config.ChannelConfig;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

public class RabbitMqChannel extends AbstractChannel {
    private final static Logger log = Logger.getLogger(RabbitMqChannel.class);
    private static final MessageSerializer serializer = new DefaultJsonSerializer();
    private final RabbitMqConnectionHolder connectionHolder;

    /**
     * @param channelConfig    channel configuration
     * @param listener         listener of the current Keycloak session
     * @param connectionHolder shared AMQP connection of this channel, owned by {@link KcListenerFactory}
     */
    public RabbitMqChannel(ChannelConfig channelConfig, KcListener listener, RabbitMqConnectionHolder connectionHolder) {
        this.setConfig(channelConfig);
        this.setListener(listener);
        this.connectionHolder = connectionHolder;
    }


    @Override
    protected void adminEvent(AdminEvent adminEvent, KcListener listener) {
        try {
            var data = convert(adminEvent);
            var routingKey = KcConst.KC_ADMIN_EVENT;
            send(data, getConfig().getExchange(), routingKey, adminEvent.getClass().getSimpleName());
        } catch (Exception ex) {
            throw new PowerimoKeycloakProviderException("Exception during event processing", ex);
        }
    }

    @Override
    protected void event(Event event, KcListener listener) {
        try {
            var data = convert(event);
            var routingKey = KcConst.KC_EVENT;
            send(data, getConfig().getExchange(), routingKey, event.getClass().getSimpleName());
        } catch (Exception ex) {
            throw new PowerimoKeycloakProviderException("Exception during event processing", ex);
        }
    }

    private void send(Object payload, String exchangeName, String routingKey, String eventType) throws JsonProcessingException {
        var data = serializer.serialize(payload);

        var propertiesBuilder = new AMQP.BasicProperties.Builder();

        Map<String, Object> headers = new HashMap<>();
        headers.put(KcConst.EVENT_TYPE_HEADER, eventType);
        headers.put(KcConst.SERVER_ID_HEADER, getListener().getListenerConfig().getServerId());
        headers.put(KcConst.SPRING_TYPE_ID_HEADER, payload.getClass().getCanonicalName());

        var properties = propertiesBuilder
                .appId(KcListenerFactory.SPI_ID)
                .headers(headers)
                .contentEncoding(StandardCharsets.UTF_8.name())
                .contentType("application/json")
                .build();

        send(data, exchangeName, routingKey, properties);
    }

    private void send(byte[] payload , String exchangeName, String routingKey, AMQP.BasicProperties properties) {
        try {
            connectionHolder.publish(exchangeName, routingKey, properties, payload);
            String s = new String(payload, StandardCharsets.UTF_8);
            log.infof("MQ message sent: %s; properties: %s", s, properties);
        } catch (Exception ex) {
            throw new PowerimoKeycloakProviderException("Exception on send message", ex);
        }
    }
}
