package com.articy.runtime.core;

import com.articy.runtime.model.ArticyObject;
import com.articy.runtime.model.Pin;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry and lookup service for all Articy objects and pins.
 * All operations are thread-safe via ConcurrentHashMap.
 */
public class ArticyDatabase {
    private final Map<Long, ArticyObject> objectRegistry = new ConcurrentHashMap<>();
    /** Secondary index for O(1) technical-name lookups (avoids O(n) full scans). */
    private final Map<String, Long> technicalNameIndex = new ConcurrentHashMap<>();
    /** Dedicated pin registry for O(1) pin lookups without scanning parent FlowObjects. */
    private final Map<Long, Pin> pinRegistry = new ConcurrentHashMap<>();

    /**
     * Registers an object in the database and updates the technical-name index.
     */
    public void registerObject(ArticyObject object) {
        objectRegistry.put(object.getId(), object);
        if (object.getTechnicalName() != null && !object.getTechnicalName().isEmpty()) {
            technicalNameIndex.put(object.getTechnicalName(), object.getId());
        }
    }

    /**
     * Registers a pin for O(1) lookup by ID.
     */
    public void registerPin(Pin pin) {
        pinRegistry.put(pin.getId(), pin);
    }

    /**
     * Retrieves a pin by its numeric ID.
     */
    public Pin getPin(long pinId) {
        return pinRegistry.get(pinId);
    }

    /**
     * Retrieves an object by its numeric ID and casts it to the requested type.
     */
    public <T extends ArticyObject> T getObject(long id, Class<T> type) {
        ArticyObject obj = objectRegistry.get(id);
        if (obj != null && type.isInstance(obj)) {
            return type.cast(obj);
        }
        return null;
    }

    /**
     * Retrieves an object by its hexadecimal string ID.
     */
    public <T extends ArticyObject> T getObject(String hexId, Class<T> type) {
        return getObject(parseHexId(hexId), type);
    }

    /**
     * Retrieves an object by its technical name using the O(1) secondary index.
     */
    public <T extends ArticyObject> T getObjectByTechnicalName(String technicalName, Class<T> type) {
        Long id = technicalNameIndex.get(technicalName);
        if (id != null) {
            return getObject(id, type);
        }
        return null;
    }

    /**
     * Parses a hexadecimal ID string into a long. Supports '0x'/'0X' prefix.
     */
    public static long parseHexId(String hexId) {
        if (hexId == null || hexId.isEmpty()) {
            return 0L;
        }
        if (hexId.startsWith("0x") || hexId.startsWith("0X")) {
            return Long.parseUnsignedLong(hexId.substring(2), 16);
        }
        return Long.parseUnsignedLong(hexId, 16);
    }
}
