package org.powerimo.keycloak.provider;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KcListenerFactoryTest {

    @Test
    void resolveChannelType() {
        assertEquals(KcListenerFactory.ChannelType.RABBIT_MQ, KcListenerFactory.resolveChannelType(null));
        assertEquals(KcListenerFactory.ChannelType.RABBIT_MQ, KcListenerFactory.resolveChannelType("RabbitMqChannel"));
        assertEquals(KcListenerFactory.ChannelType.RABBIT_MQ,
                KcListenerFactory.resolveChannelType("org.powerimo.keycloak.provider.channels.RabbitMqChannel"));
        assertEquals(KcListenerFactory.ChannelType.STUB, KcListenerFactory.resolveChannelType("StubChannel"));
        assertEquals(KcListenerFactory.ChannelType.STUB,
                KcListenerFactory.resolveChannelType("org.powerimo.keycloak.provider.channels.StubChannel"));
    }
}
