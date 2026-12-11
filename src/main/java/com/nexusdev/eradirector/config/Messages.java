package com.nexusdev.eradirector.config;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.configuration.ConfigurationSection;
import org.slf4j.Logger;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class Messages {

    private static final MiniMessage MINI_MESSAGE = MiniMessage.miniMessage();

    private final Logger logger;
    private final Map<String, String> templates = new ConcurrentHashMap<>();
    private volatile String prefix = "<dark_gray>[<gold><bold>EraDirector</bold></gold>]</dark_gray> ";

    public Messages(Logger logger) {
        this.logger = logger;
    }

    public void load(ConfigurationSection section) {
        templates.clear();
        if (section == null) {
            logger.warn("Missing 'messages' section in config.yml; fallback strings will be used.");
            return;
        }
        this.prefix = section.getString("prefix", this.prefix);
        for (String key : section.getKeys(false)) {
            String value = section.getString(key);
            if (value != null) {
                templates.put(key, value);
            }
        }
    }

    public Component parse(String rawMiniMessage, TagResolver... resolvers) {
        if (rawMiniMessage == null || rawMiniMessage.isEmpty()) {
            return Component.empty();
        }
        return MINI_MESSAGE.deserialize(rawMiniMessage, resolvers);
    }

    public Component prefixed(String key, TagResolver... resolvers) {
        String template = getTemplate(key);
        return MINI_MESSAGE.deserialize(prefix + template, resolvers);
    }

    public Component raw(String key, TagResolver... resolvers) {
        return MINI_MESSAGE.deserialize(getTemplate(key), resolvers);
    }

    public String getTemplate(String key) {
        String template = templates.get(key);
        if (template == null) {
            logger.warn("Missing message key '{}' in config.yml.", key);
            return "<red>[Missing message: " + key + "]</red>";
        }
        return template;
    }
}