/*
 * Copyright 2008-2026 Async-IO.org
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
package org.atmosphere.channels;

import java.util.List;

import org.atmosphere.channels.discord.DiscordChannel;
import org.atmosphere.channels.messenger.MessengerChannel;
import org.atmosphere.channels.slack.SlackChannel;
import org.atmosphere.channels.telegram.TelegramChannel;
import org.atmosphere.channels.whatsapp.WhatsAppChannel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring Boot auto-configuration for Atmosphere messaging channels.
 * <p>
 * Each channel activates when its credential (the bot or access token) is set
 * to a non-blank value; an empty-default placeholder leaves it off:
 * <pre>
 * atmosphere:
 *   channels:
 *     telegram:
 *       bot-token: ${TELEGRAM_BOT_TOKEN}
 *       webhook-secret: ${TELEGRAM_WEBHOOK_SECRET}
 *     slack:
 *       bot-token: ${SLACK_BOT_TOKEN}
 *       signing-secret: ${SLACK_SIGNING_SECRET}
 *     whatsapp:
 *       phone-number-id: ${WHATSAPP_PHONE_NUMBER_ID}
 *       access-token: ${WHATSAPP_ACCESS_TOKEN}
 *       app-secret: ${WHATSAPP_APP_SECRET}
 *     discord:
 *       bot-token: ${DISCORD_BOT_TOKEN}
 *     messenger:
 *       page-access-token: ${MESSENGER_PAGE_TOKEN}
 *       app-secret: ${MESSENGER_APP_SECRET}
 * </pre>
 */
@AutoConfiguration
public class ChannelsAutoConfiguration {

    @Bean
    @ConfigurationProperties(prefix = "atmosphere.channels")
    public ChannelsProperties channelsProperties() {
        return new ChannelsProperties();
    }

    @Bean
    public ChannelFilterChain channelFilterChain(List<ChannelFilter> filters) {
        return new ChannelFilterChain(filters);
    }

    @Bean
    public org.atmosphere.channels.filter.MessageSplittingFilter messageSplittingFilter() {
        return new org.atmosphere.channels.filter.MessageSplittingFilter();
    }

    @Bean
    @ConditionalOnNonBlankProperty("atmosphere.channels.telegram.bot-token")
    public TelegramChannel telegramChannel(ChannelsProperties props, ObjectProvider<ObjectMapper> objectMapper) {
        var telegram = props.getTelegram();
        return new TelegramChannel(telegram.getBotToken(), telegram.getWebhookSecret(), mapper(objectMapper));
    }

    @Bean
    @ConditionalOnNonBlankProperty("atmosphere.channels.slack.bot-token")
    public SlackChannel slackChannel(ChannelsProperties props, ObjectProvider<ObjectMapper> objectMapper) {
        var slack = props.getSlack();
        return new SlackChannel(slack.getBotToken(), slack.getSigningSecret(), mapper(objectMapper));
    }

    @Bean
    @ConditionalOnNonBlankProperty("atmosphere.channels.discord.bot-token")
    public DiscordChannel discordChannel(ChannelsProperties props, ObjectProvider<ObjectMapper> objectMapper,
                                         ObjectProvider<ChannelWebhookController> webhookControllerProvider) {
        var discord = props.getDiscord();
        // Use ObjectProvider to break circular dependency: DiscordChannel is a
        // MessagingChannel collected into ChannelWebhookController's List<MessagingChannel>.
        // The provider defers resolution until the first message arrives via the Gateway.
        var channel = new DiscordChannel(discord.getBotToken(), mapper(objectMapper),
                msg -> webhookControllerProvider.getObject().routeMessage(msg));
        channel.start();
        return channel;
    }

    @Bean
    @ConditionalOnNonBlankProperty("atmosphere.channels.whatsapp.access-token")
    public WhatsAppChannel whatsAppChannel(ChannelsProperties props, ObjectProvider<ObjectMapper> objectMapper) {
        var whatsapp = props.getWhatsapp();
        return new WhatsAppChannel(whatsapp.getPhoneNumberId(), whatsapp.getAccessToken(),
                whatsapp.getAppSecret(), mapper(objectMapper));
    }

    @Bean
    @ConditionalOnNonBlankProperty("atmosphere.channels.messenger.page-access-token")
    public MessengerChannel messengerChannel(ChannelsProperties props, ObjectProvider<ObjectMapper> objectMapper) {
        var messenger = props.getMessenger();
        return new MessengerChannel(messenger.getPageAccessToken(), messenger.getAppSecret(),
                mapper(objectMapper));
    }

    @Bean
    public ChannelWebhookController channelWebhookController(List<MessagingChannel> channels,
                                                              ChannelFilterChain filterChain,
                                                              ChannelsProperties props) {
        return new ChannelWebhookController(channels, filterChain,
                SeenMessageCache.from(props.getDedup()));
    }

    @Bean
    @ConditionalOnClass(name = "org.atmosphere.ai.AiConfig")
    public ChannelAiBridge channelAiBridge(List<MessagingChannel> channels,
                                           ChannelFilterChain filterChain,
                                           ChannelWebhookController webhookController,
                                           ObjectProvider<org.atmosphere.ai.AiEnvironment> aiEnvironment) {
        // The context's AiEnvironment (the Atmosphere starter registers it):
        // the raw LLM fallback answers with this application's settings.
        var bridge = new ChannelAiBridge(channels, filterChain, aiEnvironment.getIfAvailable());
        webhookController.addMessageHandler(bridge::handleMessage);
        return bridge;
    }

    /** The context's Jackson 3 mapper. Spring Boot 3 registers none: its own is Jackson 2. */
    private static ObjectMapper mapper(ObjectProvider<ObjectMapper> provider) {
        return provider.getIfAvailable(() -> JsonMapper.builder().build());
    }
}
