package org.powerimo.keycloak.provider;

import lombok.NonNull;
import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.powerimo.keycloak.provider.channels.HostChannel;
import org.powerimo.keycloak.provider.channels.RabbitMqChannel;
import org.powerimo.keycloak.provider.channels.RabbitMqConnectionHolder;
import org.powerimo.keycloak.provider.channels.StubChannel;
import org.powerimo.keycloak.provider.config.ChannelConfig;
import org.powerimo.keycloak.provider.config.YamlConfig;
import org.powerimo.keycloak.provider.config.YamlConfigReader;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * SPI entry point.
 * <p>
 * Keycloak creates one factory per server and calls {@link #create(KeycloakSession)} for every session
 * that fires an event. Everything expensive therefore lives here and is shared between sessions:
 * the configuration is read once in {@link #init(Config.Scope)} and every enabled RabbitMQ channel
 * gets one long-lived {@link RabbitMqConnectionHolder}, closed in {@link #close()}.
 */
public class KcListenerFactory implements EventListenerProviderFactory {
    private static final Logger log = Logger.getLogger(KcListenerFactory.class);
    public static final String SPI_ID = "mq-sender";
    public static final String CONFIG_FILE_PROPERTY = SPI_ID + "-config-file";

    enum ChannelType { RABBIT_MQ, STUB }

    private YamlConfig config = new YamlConfig();
    private final List<ChannelConfig> activeChannels = new ArrayList<>();
    private final Map<ChannelConfig, RabbitMqConnectionHolder> connectionHolders = new IdentityHashMap<>();

    @Override
    public KcListener create(KeycloakSession keycloakSession) {
        var listener = new KcListener(keycloakSession, config);

        // create default Publishing channel as a parent to child channels
        HostChannel hostChannel = new HostChannel();
        listener.setPublishingChannel(hostChannel);

        // child channels are lightweight: they reuse the connections created in init()
        for (var channelConfig : activeChannels) {
            hostChannel.addChannel(createPublishingChannel(channelConfig, listener));
        }

        return listener;
    }

    @Override
    public void init(Config.Scope scope) {
        log.infof("%s initialized...", SPI_ID);

        var configFilePath = scope.get(CONFIG_FILE_PROPERTY);
        if (configFilePath == null) {
            configFilePath = YamlConfigReader.DEFAULT_PATH;
        }
        var yamlConfigReader = new YamlConfigReader(configFilePath);
        log.infof("Config file is exist: %s; path: %s", yamlConfigReader.isConfigFileExist(), configFilePath);

        config = yamlConfigReader.readConfig();
        setupChannels();

        log.infof("%s initialization complete. Active channels: %d", SPI_ID, activeChannels.size());
    }

    private void setupChannels() {
        if (!config.isEnabled()) {
            log.warnf("%s is disabled in the config file (enabled: false or missing). Events will not be published.", SPI_ID);
            return;
        }

        for (var channelConfig : config.getChannels()) {
            if (!channelConfig.isEnabled()) {
                log.infof("Channel %s is disabled and will be skipped", channelConfig.getId());
                continue;
            }
            if (resolveChannelType(channelConfig.getChannelClassName()) == ChannelType.RABBIT_MQ) {
                try {
                    connectionHolders.put(channelConfig, new RabbitMqConnectionHolder(channelConfig));
                } catch (Exception ex) {
                    throw new PowerimoKeycloakProviderException("Invalid RabbitMQ settings of channel " + channelConfig.getId(), ex);
                }
            }
            activeChannels.add(channelConfig);
            log.infof("Channel registered: %s", channelConfig);
        }
    }

    @Override
    public void postInit(KeycloakSessionFactory keycloakSessionFactory) {
        log.infof("%s factory started", SPI_ID);
    }

    @Override
    public void close() {
        connectionHolders.values().forEach(RabbitMqConnectionHolder::close);
        connectionHolders.clear();
        activeChannels.clear();
        log.infof("%s factory closed", SPI_ID);
    }

    @Override
    public String getId() {
        return SPI_ID;
    }

    /**
     * Accepts both the simple and the fully-qualified class name. Unknown or empty values fall back to RabbitMQ.
     */
    static ChannelType resolveChannelType(String channelClassName) {
        if (StubChannel.class.getName().equals(channelClassName) || StubChannel.class.getSimpleName().equals(channelClassName)) {
            return ChannelType.STUB;
        }
        return ChannelType.RABBIT_MQ;
    }

    private PublishingChannel createPublishingChannel(@NonNull ChannelConfig config, @NonNull KcListener listener) {
        return switch (resolveChannelType(config.getChannelClassName())) {
            case STUB -> new StubChannel(config, listener);
            case RABBIT_MQ -> new RabbitMqChannel(config, listener, connectionHolders.get(config));
        };
    }
}
