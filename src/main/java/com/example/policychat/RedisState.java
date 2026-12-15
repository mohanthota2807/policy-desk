package com.example.policychat;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Supplier;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("redis")
final class RedisState {
    private final RedissonClient client;
    private final ObjectMapper json;
    private final String prefix;

    RedisState(ObjectMapper json, @Value("${desk.redis-password}") String file,
               @Value("${desk.namespace:policy}") String namespace) throws IOException {
        this.json = json;
        prefix = namespace + ":";
        Config config = new Config();
        config.setCodec(StringCodec.INSTANCE);
        config.useSingleServer().setAddress("redis://127.0.0.1:56379")
                .setPassword(Files.readString(Path.of(file)).strip())
                .setConnectionMinimumIdleSize(1).setConnectionPoolSize(10);
        client = Redisson.create(config);
    }

    @PreDestroy
    void close() { client.shutdown(); }

    <T> T locked(String owner, Supplier<T> action) {
        var lock = client.getLock(prefix + "lock:" + owner);
        lock.lock();
        try { return action.get(); }
        finally { lock.unlock(); }
    }

    <T> T get(String key, Class<T> type) {
        String value = client.<String>getBucket(prefix + key).get();
        if (value == null) return null;
        try { return json.readValue(value, type); }
        catch (IOException error) { throw new IllegalStateException("Invalid stored state"); }
    }

    void put(String key, Object value, Duration ttl) {
        try { client.<String>getBucket(prefix + key).set(json.writeValueAsString(value), ttl); }
        catch (IOException error) { throw new IllegalStateException("Cannot save state"); }
    }

    void delete(String key) { client.getBucket(prefix + key).delete(); }
}
