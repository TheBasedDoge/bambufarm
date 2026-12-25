package com.tfyre.bambu.printer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import io.quarkus.runtime.Shutdown;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Maps an Etsy listing (optionally down to a specific variation combination, e.g. color/size) to a gcode project
 * file + plate in the batch print library. Persisted as JSON, same pattern as {@link PrintQueueService}.
 */
@ApplicationScoped
public class EtsyMappingService {

    public record MappingKey(long listingId, String variationSignature) {

        /**
         * Builds the signature used to key a mapping: variations sorted by name, joined as "name=value;name=value".
         * Two transactions of the same listing with the same variation choices resolve to the same signature so a
         * mapping is reused automatically.
         */
        public static String signatureOf(final List<EtsyApiClient.Variation> variations) {
            return variations.stream()
                    .sorted((a, b) -> a.propertyName().compareToIgnoreCase(b.propertyName()))
                    .map(v -> v.propertyName() + "=" + v.value())
                    .reduce((a, b) -> a + ";" + b)
                    .orElse("");
        }

        public String storageKey() {
            return listingId + "|" + variationSignature;
        }
    }

    /**
     * A listing's print recipe: one or more parts, each possibly needing several copies per unit ordered.
     *
     * @param productCode optional shared-stock identity. On-hand stock is normally keyed per marketplace listing,
     *                    so the same physical product sold on both Etsy and eBay keeps two unrelated counts - set
     *                    the same code on both and they draw from one pool instead. Null/blank keeps the old
     *                    per-listing behaviour, which is what every existing mapping deserialises to.
     */
    public record MappingEntry(List<MappingPart> parts, String productCode) {

        public MappingEntry(final List<MappingPart> parts) {
            this(parts, null);
        }
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    jakarta.enterprise.inject.Instance<PartCatalog> catalog;

    private final Map<String, MappingEntry> data = new HashMap<>();
    private boolean dirty;

    private Path getPath() {
        return Path.of(config.etsy().mappingFile());
    }

    @PostConstruct
    synchronized void load() {
        final Path path = getPath();
        if (!Files.exists(path)) {
            return;
        }
        try {
            final Map<String, MappingEntry> loaded = mapper.readValue(path.toFile(), new TypeReference<Map<String, MappingEntry>>() {
            });
            data.putAll(loaded);
            Log.infof("EtsyMappingService: loaded %d listing mapping(s) from %s", loaded.size(), path);
        } catch (IOException ex) {
            Log.errorf(ex, "EtsyMappingService: cannot load %s: %s", path, ex.getMessage());
        }
    }

    private synchronized void save() {
        if (!dirty) {
            return;
        }
        try {
            JsonStore.write(mapper, getPath(), data);
            dirty = false;
        } catch (IOException ex) {
            Log.errorf(ex, "EtsyMappingService: cannot save %s: %s", getPath(), ex.getMessage());
        }
    }

    @Shutdown
    void onShutdown() {
        save();
    }

    /** Looks up a mapping for the exact listing+variation combination, falling back to a listing-wide (no-variation) mapping. */
    public Optional<MappingEntry> find(final long listingId, final List<EtsyApiClient.Variation> variations) {
        return findRaw(listingId, variations).map(this::resolved);
    }

    private synchronized Optional<MappingEntry> findRaw(final long listingId, final List<EtsyApiClient.Variation> variations) {
        final String signature = MappingKey.signatureOf(variations);
        final Optional<MappingEntry> exact = Optional.ofNullable(data.get(new MappingKey(listingId, signature).storageKey()));
        if (exact.isPresent()) {
            return exact;
        }
        return Optional.ofNullable(data.get(new MappingKey(listingId, "").storageKey()));
    }

    /**
     * The entry with its parts' slices as the {@link PartCatalog} has them. Done outside this service's lock: the
     * catalog reads the raw mappings under its own, and the two locks must never be taken in opposite orders.
     */
    private MappingEntry resolved(final MappingEntry e) {
        return catalog.isResolvable() ? new MappingEntry(catalog.get().resolve(e.parts()), e.productCode()) : e;
    }

    /** An editor that still speaks in files just saved {@code e}: its parts' slices become the catalog's. */
    private void synced(final MappingEntry e) {
        if (catalog.isResolvable() && e != null) {
            e.parts().forEach(catalog.get()::syncFrom);
        }
    }

    /**
     * The storage key a lookup for this listing+variation would resolve to (the exact variation key if one is
     * stored, else the listing-wide base key), or empty when neither is mapped. Used to key on-hand stock to the
     * same granularity as the mapping.
     */
    public synchronized Optional<String> findKey(final long listingId, final List<EtsyApiClient.Variation> variations) {
        final String signature = MappingKey.signatureOf(variations);
        final String exact = new MappingKey(listingId, signature).storageKey();
        if (data.containsKey(exact)) {
            return Optional.of(exact);
        }
        final String base = new MappingKey(listingId, "").storageKey();
        return data.containsKey(base) ? Optional.of(base) : Optional.empty();
    }

    public void set(final long listingId, final List<EtsyApiClient.Variation> variations, final MappingEntry entry) {
        synchronized (this) {
            final String signature = MappingKey.signatureOf(variations);
            data.put(new MappingKey(listingId, signature).storageKey(), entry);
            dirty = true;
            save();
        }
        synced(entry);
    }

    public synchronized void remove(final long listingId, final List<EtsyApiClient.Variation> variations) {
        final String signature = MappingKey.signatureOf(variations);
        data.remove(new MappingKey(listingId, signature).storageKey());
        dirty = true;
        save();
    }

    /** All stored mappings by storage key ("listingId|variationSignature"), for the Mappings tab. */
    public Map<String, MappingEntry> entries() {
        final Map<String, MappingEntry> out = new java.util.LinkedHashMap<>();
        rawEntries().forEach((k, v) -> out.put(k, resolved(v)));
        return out;
    }

    /** One mapping by its storage key, without going through all the others. */
    public java.util.Optional<MappingEntry> entry(final String storageKey) {
        final MappingEntry raw;
        synchronized (this) {
            raw = data.get(storageKey);
        }
        return java.util.Optional.ofNullable(raw).map(this::resolved);
    }

    /** As stored, without the catalog's slices - for the catalog itself. */
    public synchronized Map<String, MappingEntry> rawEntries() {
        return Map.copyOf(data);
    }

    /** Replaces a mapping by its raw storage key (used by the Mappings tab's editor). */
    public void putByKey(final String storageKey, final MappingEntry entry) {
        synchronized (this) {
            data.put(storageKey, entry);
            dirty = true;
            save();
        }
        synced(entry);
    }

    /** Deletes a mapping by its raw storage key (used by the Mappings tab). */
    public synchronized void removeByKey(final String storageKey) {
        if (data.remove(storageKey) != null) {
            dirty = true;
            save();
        }
    }

}
