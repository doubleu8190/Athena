package com.athena.graph.core;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public final class StateCodecRegistry {

    private final ConcurrentHashMap<String, StateCodec<?>> codecs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<StateUpcaster>> upcasters = new ConcurrentHashMap<>();
    private final ObjectMapper mapper = JacksonConfig.sharedJsonMapper();

    public StateCodecRegistry() {
        this(List.of());
    }

    @Autowired(required = false)
    public StateCodecRegistry(List<StateUpcaster> initialUpcasters) {
        if (initialUpcasters != null) {
            initialUpcasters.forEach(this::registerUpcaster);
        }
    }

    public void registerCodec(StateCodec<?> codec) {
        codecs.put(codec.codecId(), codec);
    }

    public void registerUpcaster(StateUpcaster upcaster) {
        if (upcaster == null) {
            return;
        }
        upcasters
                .computeIfAbsent(upcaster.codecId(), ignored -> new CopyOnWriteArrayList<>())
                .add(upcaster);
    }

    @SuppressWarnings("unchecked")
    public <T> byte[] encode(Channel<T, ?> channel, T value) {
        StateCodec<T> codec = resolveCodec(channel);
        return codec.encode(value);
    }

    public <T> T decode(String codecId, int sourceSchemaVersion, byte[] rawBytes, Channel<T, ?> channel) {
        StateCodec<T> codec = resolveCodec(channel, codecId);
        byte[] upgraded = applyUpcasters(codecId, sourceSchemaVersion, codec.schemaVersion(), rawBytes);
        return codec.decode(upgraded, codec.schemaVersion());
    }

    @SuppressWarnings("unchecked")
    public <T> StateCodec<T> resolveCodec(Channel<T, ?> channel) {
        return resolveCodec(channel, channel.codecId());
    }

    @SuppressWarnings("unchecked")
    private <T> StateCodec<T> resolveCodec(Channel<T, ?> channel, String codecId) {
        StateCodec<?> existing = codecs.get(codecId);
        if (existing != null) {
            return (StateCodec<T>) existing;
        }
        JavaType javaType = inferJavaType(channel, codecId);
        return new JacksonJsonStateCodec<>(codecId, channel.schemaVersion(), javaType, mapper);
    }

    private JavaType inferJavaType(Channel<?, ?> channel, String codecId) {
        if (codecId.startsWith(JacksonJsonStateCodec.LIST_CODEC_PREFIX)) {
            String elementClassName = codecId.substring(JacksonJsonStateCodec.LIST_CODEC_PREFIX.length());
            try {
                Class<?> elementClass = Class.forName(elementClassName);
                return mapper.getTypeFactory().constructCollectionType(List.class, elementClass);
            } catch (ClassNotFoundException e) {
                throw new GraphCheckpointException(
                        "Cannot resolve list element class: " + elementClassName, e);
            }
        }
        return mapper.constructType(channel.stateType());
    }

    private byte[] applyUpcasters(
            String codecId, int sourceVersion, int targetVersion, byte[] rawBytes) {
        if (sourceVersion < 1) {
            throw new GraphCheckpointException(
                    "Invalid source schema version " + sourceVersion + " for codec '" + codecId + "'");
        }
        if (sourceVersion > targetVersion) {
            throw new GraphCheckpointException(
                    "Incompatible schema version for codec '"
                            + codecId
                            + "': source v"
                            + sourceVersion
                            + " > target v"
                            + targetVersion);
        }
        if (sourceVersion == targetVersion) {
            return rawBytes;
        }
        List<StateUpcaster> chain = upcasters.get(codecId);
        if (chain == null || chain.isEmpty()) {
            throw new GraphCheckpointException(
                    "Missing upcaster chain for codec '"
                            + codecId
                            + "' from v"
                            + sourceVersion
                            + " to v"
                            + targetVersion);
        }
        byte[] current = rawBytes;
        int currentVersion = sourceVersion;
        List<StateUpcaster> sorted = chain.stream()
                .sorted(Comparator.comparingInt(StateUpcaster::sourceSchemaVersion))
                .toList();
        for (StateUpcaster upcaster : sorted) {
            if (upcaster.sourceSchemaVersion() == currentVersion
                    && upcaster.targetSchemaVersion() <= targetVersion) {
                current = upcaster.upcast(current);
                currentVersion = upcaster.targetSchemaVersion();
            }
            if (currentVersion >= targetVersion) {
                break;
            }
        }
        if (currentVersion < targetVersion) {
            throw new GraphCheckpointException(
                    "Missing upcaster path for codec '"
                            + codecId
                            + "' from v"
                            + currentVersion
                            + " to v"
                            + targetVersion);
        }
        return current;
    }
}
