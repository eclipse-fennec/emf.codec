/********************************************************************
 * Copyright (c) 2026 Contributors to the Eclipse Foundation.
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *   Data In Motion Consulting - initial implementation
 ********************************************************************/
package org.eclipse.fennec.codec.metadata.type;

import static org.eclipse.fennec.codec.metadata.provider.CodecAnnotationConstants.*;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.logging.Logger;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAnnotation;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.fennec.codec.metadata.model.codec.ClassCodecAspect;
import org.eclipse.fennec.codec.metadata.model.codec.FallbackStrategy;
import org.eclipse.fennec.codec.metadata.provider.CodecAspectProvider;
import org.eclipse.fennec.emf.osgi.metadata.MetadataHandler;
import org.eclipse.fennec.emf.osgi.metadata.MetadataService;
import org.eclipse.fennec.emf.osgi.model.metadata.ClassMetadata;
import org.eclipse.fennec.emf.osgi.model.metadata.MetadataRegistry;
import org.eclipse.fennec.emf.osgi.model.metadata.PackageMetadata;

/**
 * Service for managing type discriminator registries across multiple mapIds.
 * <p>
 * This service acts as the parent container for all {@link TypeDiscriminatorRegistry}
 * instances. Each registry is scoped to a specific mapId (namespace), allowing
 * the same discriminator value to map to different EClasses in different contexts.
 * </p>
 *
 * <h3>MapId Concept</h3>
 * <p>
 * A mapId identifies a specific type discrimination context. Common patterns:
 * </p>
 * <ul>
 *   <li>{@code "iot-sensors"} - IoT sensor devices</li>
 *   <li>{@code "lorawan-devices"} - LoRaWAN devices</li>
 *   <li>Package nsURI - Using the EPackage namespace as mapId</li>
 * </ul>
 *
 * <h3>Population from MetadataService</h3>
 * <p>
 * The service can be populated automatically from a {@link MetadataService} by
 * scanning all registered packages for {@code typeMapping/{mapId}} annotation sources
 * and discriminator values.
 * </p>
 *
 * <h3>Usage Example</h3>
 * <pre>{@code
 * TypeDiscriminatorService service = TypeDiscriminatorService.fromMetadataService(metadataService);
 *
 * // Resolve type in "iot-sensors" context
 * EClass sensorClass = service.getEClass("iot-sensors", "temp-sensor");
 *
 * // Get discriminator for serialization
 * String discriminator = service.getDiscriminatorValue("iot-sensors", sensorClass);
 * }</pre>
 *
 * @see TypeDiscriminatorRegistry
 * @see ClassCodecAspect#getDiscriminatorValue()
 * @author Mark Hoffmann
 * @since 1.0
 */
public class TypeDiscriminatorService implements MetadataHandler, TypeDiscriminatorReader {

    private static final Logger LOGGER = Logger.getLogger(TypeDiscriminatorService.class.getName());

    /** Default mapId used when no specific mapId is provided */
    public static final String DEFAULT_MAP_ID = "default";

    private final Map<String, TypeDiscriminatorRegistry> registries = new ConcurrentHashMap<>();

    /**
     * Class to mapId assignments that come from configuration rather than a
     * {@code typeMapping/{mapId}} annotation (issue #239). Checked before the annotations of
     * the same class, so an option wins over the model.
     */
    private final Map<EClass, String> assignedMapIds = new ConcurrentHashMap<>();

    /**
     * Finds the registered versions of an nsURI, so a class URI named by a mapping annotation
     * can be resolved without the global {@link EPackage.Registry#INSTANCE} (issue #207).
     * <p>
     * Never the live package list of the {@link MetadataRegistry}: this is used at read time,
     * while other threads register and unregister packages (issue #352). A service built from
     * a {@link MetadataService} asks that service, a handler-managed one knows its packages
     * from the callbacks.
     * </p>
     */
    private final Function<String, List<PackageMetadata>> packageLookup;

    /** The packages announced through the {@link MetadataHandler} callbacks, by nsURI. */
    private final Map<String, List<PackageMetadata>> announcedPackages = new ConcurrentHashMap<>();

    /**
     * Cache of per-{@link PackageMetadata} discriminator views (B.6). Each view is a service
     * holding only that one package's registries, built once via {@link #onPackageRegistered}
     * and reused (immutable after build) to compose per-load effective views. Keyed by
     * PackageMetadata instance (fingerprint-stable), so distinct versions get distinct entries.
     */
    private static final Map<PackageMetadata, TypeDiscriminatorService> PER_PACKAGE_VIEW =
            new ConcurrentHashMap<>();

    /**
     * Creates an empty TypeDiscriminatorService.
     */
    public TypeDiscriminatorService() {
        this.packageLookup = nsURI -> announcedPackages.getOrDefault(nsURI, List.of());
    }

    private TypeDiscriminatorService(Function<String, List<PackageMetadata>> packageLookup) {
        this.packageLookup = packageLookup;
    }

    /**
     * Creates a TypeDiscriminatorService populated from a MetadataService.
     * <p>
     * This method iterates through all registered metadata and extracts discriminator
     * mappings from {@link ClassCodecAspect} instances.
     * </p>
     *
     * @param metadataService the metadata service to scan
     * @return a new service populated with discriminator mappings
     */
    public static TypeDiscriminatorService fromMetadataService(MetadataService metadataService) {
        Objects.requireNonNull(metadataService, "metadataService must not be null");

        TypeDiscriminatorService service =
                new TypeDiscriminatorService(metadataService::getPackageMetadataVersions);
        for (PackageMetadata packageMetadata : RegisteredPackages.snapshot(metadataService)) {
            service.registerPackage(packageMetadata, metadataService);
        }
        return service;
    }

    /**
     * Builds a per-load, version-scoped discriminator reader by composing per-package views
     * (B.6). For each nsURI the composition uses the version pinned for this load (if any),
     * else all registered versions of that nsURI. Contributions are merged per mapId; a value
     * that maps to two different classes across contributions is a hard error (never last-wins).
     * <p>
     * A pin lookup rather than a concrete resolver type is used to avoid a bundle dependency on
     * the codec-side {@code PackageResolver}; pass {@code packageResolver::pinnedVersion}.
     * </p>
     *
     * @param metadataService the metadata service to scan
     * @param pinnedVersionLookup nsURI -&gt; pinned {@link PackageMetadata} (may return null); may be null
     * @return a composed service scoped to the selected versions
     */
    public static TypeDiscriminatorService composedFor(MetadataService metadataService,
            Function<String, PackageMetadata> pinnedVersionLookup) {
        Objects.requireNonNull(metadataService, "metadataService must not be null");
        TypeDiscriminatorService composed =
                new TypeDiscriminatorService(metadataService::getPackageMetadataVersions);
        List<PackageMetadata> registered = RegisteredPackages.snapshot(metadataService);
        for (PackageMetadata pm : selectVersions(registered, pinnedVersionLookup)) {
            composed.mergePackageView(perPackageView(pm, metadataService), pm);
        }
        return composed;
    }

    /**
     * Selects, per nsURI, the pinned version (if any) or all registered versions.
     */
    private static List<PackageMetadata> selectVersions(List<PackageMetadata> registered,
            Function<String, PackageMetadata> pinnedVersionLookup) {
        Map<String, List<PackageMetadata>> byNsURI = new LinkedHashMap<>();
        for (PackageMetadata pm : registered) {
            EPackage ePackage = pm.getEPackage();
            String nsURI = ePackage != null ? ePackage.getNsURI() : null;
            if (nsURI == null) {
                continue;
            }
            byNsURI.computeIfAbsent(nsURI, k -> new ArrayList<>()).add(pm);
        }
        List<PackageMetadata> selected = new ArrayList<>();
        for (Map.Entry<String, List<PackageMetadata>> entry : byNsURI.entrySet()) {
            PackageMetadata pinned = pinnedVersionLookup != null
                    ? pinnedVersionLookup.apply(entry.getKey()) : null;
            if (pinned != null) {
                selected.add(pinned);
            } else {
                selected.addAll(entry.getValue());
            }
        }
        return selected;
    }

    /**
     * Returns the cached per-package discriminator view for a PackageMetadata, building it once.
     * <p>
     * Lock order: the lock of the metadata service first, then this map. An unregistration
     * evicts from the map with that lock held, so the view, which reads aspects under it, must
     * not be built inside the map (issue #355). It is cached only while the package is
     * registered, otherwise nothing would evict it again.
     * </p>
     */
    static TypeDiscriminatorService perPackageView(PackageMetadata packageMetadata,
            MetadataService metadataService) {
        TypeDiscriminatorService cached = PER_PACKAGE_VIEW.get(packageMetadata);
        if (cached != null) {
            return cached;
        }
        TypeDiscriminatorService view = new TypeDiscriminatorService();
        view.registerPackage(packageMetadata, metadataService);
        metadataService.update(() -> {
            if (metadataService.getPackageMetadataByFingerprint(packageMetadata.getModelFingerprint())
                    .filter(registered -> registered == packageMetadata).isPresent()) {
                PER_PACKAGE_VIEW.putIfAbsent(packageMetadata, view);
            }
        });
        return PER_PACKAGE_VIEW.getOrDefault(packageMetadata, view);
    }

    /**
     * Merges a per-package view's registries into this composed service, detecting value
     * collisions (same mapId + value -> different class) as hard errors (B.6 §7.4).
     */
    private void mergePackageView(TypeDiscriminatorService view, PackageMetadata source) {
        for (String mapId : view.getMapIds()) {
            TypeDiscriminatorRegistry src = view.getRegistry(mapId);
            if (src == null) {
                continue;
            }
            TypeDiscriminatorRegistry dst = getOrCreateRegistry(mapId);
            if (dst.getDiscriminatorPath() == null && src.getDiscriminatorPath() != null) {
                dst.setDiscriminatorPath(src.getDiscriminatorPath());
            }
            if (dst.getFallbackStrategy() == FallbackStrategy.SKIP
                    && src.getFallbackStrategy() != FallbackStrategy.SKIP) {
                dst.setFallbackStrategy(src.getFallbackStrategy());
            }
            if (dst.getFallbackEClass() == null && src.getFallbackEClass() != null) {
                dst.setFallbackEClass(src.getFallbackEClass());
            }
            for (Map.Entry<String, EClass> mapping : src.valueMappings().entrySet()) {
                String value = mapping.getKey();
                EClass eClass = mapping.getValue();
                EClass existing = dst.getEClass(value);
                if (existing != null && existing != eClass) {
                    String nsURI = source.getEPackage() != null ? source.getEPackage().getNsURI() : "?";
                    throw new IllegalStateException(String.format(
                        "Discriminator value collision under multi-version: mapId '%s' value '%s' maps to "
                        + "both %s and %s (package %s). Pass codec.rootFingerprint to select one version.",
                        mapId, value, existing.getName(), eClass.getName(), nsURI));
                }
                dst.register(value, eClass);
            }
        }
    }

    // ========================================================================
    // MetadataHandler implementation
    // ========================================================================

    /**
     * Called when a package is registered with the MetadataWhiteboard.
     * <p>
     * Incrementally scans the package's ClassMetadata for discriminator annotations
     * and registers them, rather than rebuilding the entire service.
     * </p>
     *
     * @param packageMetadata the newly registered package metadata
     */
    @Override
    public void onPackageRegistered(PackageMetadata packageMetadata) {
        if (packageMetadata == null) {
            return;
        }
        String nsURI = packageMetadata.getNsURI();
        if (nsURI != null) {
            announcedPackages.compute(nsURI, (key, known) -> with(known, packageMetadata));
        }
        // A handler added late is replayed the registered packages one by one, and a mapping may
        // name a class in one that is still to come. The live list is safe to read here, the
        // callback runs under the write lock of the service. A package that is being registered
        // is not in the registry yet, then what was announced so far is all there is.
        registerPackage(packageMetadata, packageMetadata.eContainer() instanceof MetadataRegistry registry
                ? uri -> registry.getPackages().stream().filter(pm -> uri.equals(pm.getNsURI())).toList()
                : packageLookup, TypeDiscriminatorService::classAspect);
    }

    private static List<PackageMetadata> with(List<PackageMetadata> known, PackageMetadata added) {
        List<PackageMetadata> result = known == null ? new ArrayList<>() : new ArrayList<>(known);
        if (!result.contains(added)) {
            result.add(added);
        }
        return List.copyOf(result);
    }

    private static List<PackageMetadata> without(List<PackageMetadata> known, PackageMetadata removed) {
        List<PackageMetadata> result = known.stream().filter(pm -> pm != removed).toList();
        return result.isEmpty() ? null : result;
    }

    /** Registers the discriminator mappings of a package published by the service. */
    private void registerPackage(PackageMetadata packageMetadata, MetadataService metadataService) {
        registerPackage(packageMetadata, metadataService::getPackageMetadataVersions,
                classMetadata -> CodecAspectProvider.codecAspect(metadataService, classMetadata.getEClass(),
                        ClassCodecAspect.class));
    }

    /**
     * Registers the discriminator mappings of one package.
     *
     * @param packageMetadata the package
     * @param lookup finds the registered versions of an nsURI, for mappings into other packages
     * @param aspects finds the codec aspect of a class, {@code null} if it has none
     */
    private void registerPackage(PackageMetadata packageMetadata,
            Function<String, List<PackageMetadata>> lookup, Function<ClassMetadata, ClassCodecAspect> aspects) {
        // Phase 1: register discriminator values from ClassCodecAspect
        for (ClassMetadata classMetadata : packageMetadata.getClasses()) {
            registerFromClassMetadata(classMetadata, aspects);
        }

        // Phase 2: scan raw annotations for fallback config and inline mappings
        EPackage ePackage = packageMetadata.getEPackage();
        if (ePackage != null) {
            Function<String, EClass> eClassResolver =
                    uri -> resolveEClassFromUri(uri, ePackage, lookup);
            registerAnnotationMappings(ePackage, eClassResolver);
        }
    }

    /**
     * Called when a package is unregistered from the MetadataWhiteboard.
     * <p>
     * Removes all discriminator mappings for EClasses from the specified package.
     * </p>
     *
     * @param packageMetadata the package metadata being unregistered
     */
    @Override
    public void onPackageUnregistered(PackageMetadata packageMetadata) {
        unregisterPackage(packageMetadata);
    }

    /**
     * Scans all EClasses in a package for typeMapping fallback configuration and
     * all EReferences for inlineMapping annotations.
     * <p>
     * This complements {@link #registerFromClassMetadata(ClassMetadata)} which only
     * extracts discriminator values from {@link ClassCodecAspect}. This method handles:
     * <ul>
     *   <li>Fallback strategy and fallbackEClass from typeMapping annotations</li>
     *   <li>Inline mappings from inlineMapping annotations on EReferences</li>
     * </ul>
     * </p>
     *
     * @param ePackage the package to scan
     * @param eClassResolver function that resolves EClass URI strings to EClass instances
     */
    private void registerAnnotationMappings(EPackage ePackage, Function<String, EClass> eClassResolver) {
        for (EClassifier classifier : ePackage.getEClassifiers()) {
            if (!(classifier instanceof EClass eClass)) {
                continue;
            }

            // Scan typeMapping/{mapId} annotations for fallback config
            for (EAnnotation ann : eClass.getEAnnotations()) {
                String source = ann.getSource();
                String mapId = extractMapIdFromSource(source);
                if (mapId != null) {
                    registerFallbackConfig(mapId, ann.getDetails().map());
                }
            }

            // Scan EReferences for inlineMapping annotations
            for (EReference ref : eClass.getEReferences()) {
                EAnnotation inlineAnn = ref.getEAnnotation(INLINE_MAPPING_SOURCE);
                if (inlineAnn != null) {
                    registerInlineMappings(ref, inlineAnn.getDetails().map(), eClassResolver);
                }
            }
        }
    }

    /**
     * Registers fallback configuration from a typeMapping annotation's details.
     * <p>
     * Only sets fallbackStrategy and fallbackEClass; does not register mapping entries
     * (those are already handled by {@link #registerFromClassMetadata}).
     * </p>
     *
     * @param mapId the mapId extracted from the annotation source
     * @param details the annotation details
     */
    private void registerFallbackConfig(String mapId, Map<String, String> details) {
        String fallbackStrategyStr = details.get(KEY_FALLBACK_STRATEGY);
        if (fallbackStrategyStr != null && !fallbackStrategyStr.isEmpty()) {
            TypeDiscriminatorRegistry registry = getOrCreateRegistry(mapId);
            try {
                registry.setFallbackStrategy(FallbackStrategy.valueOf(fallbackStrategyStr));
            } catch (IllegalArgumentException e) {
                LOGGER.warning("[" + mapId + "] Invalid fallbackStrategy: " + fallbackStrategyStr);
            }
        }

        String fallbackEClassUri = details.get(KEY_FALLBACK_ECLASS);
        if (fallbackEClassUri != null && !fallbackEClassUri.isEmpty()) {
            TypeDiscriminatorRegistry registry = getOrCreateRegistry(mapId);
            registry.setFallbackEClass(fallbackEClassUri);
        }
    }

    /**
     * Resolves an EClass URI string named by a mapping annotation, using the package that
     * carries the annotation as context.
     * <p>
     * Supports fragment-based URIs (e.g., "http://example.org/1.0#//ClassName"). A URI naming
     * a class in <b>another</b> package is resolved through the packages the metadata service
     * knows — the same ones the discriminator view is being built from — before the global
     * {@link EPackage.Registry#INSTANCE} is consulted at all.
     * </p>
     * <p>
     * The registry is the whole point: a runtime that publishes its models through the
     * metadata whiteboard puts nothing in the global registry, so a cross-package mapping
     * resolved from there alone finds nothing and the mapping is dropped silently
     * (issue #207). The global registry stays as the last tier, for genuinely foreign
     * packages the whiteboard does not carry.
     * </p>
     *
     * @param uriStr the EClass URI named by the annotation
     * @param contextPackage the package carrying the annotation
     * @param lookup finds the registered versions of an nsURI
     * @return the resolved EClass, or {@code null} if not found
     */
    private static EClass resolveEClassFromUri(String uriStr, EPackage contextPackage,
            Function<String, List<PackageMetadata>> lookup) {
        if (uriStr == null || uriStr.isEmpty()) {
            return null;
        }
        try {
            URI uri = URI.createURI(uriStr);
            String fragment = uri.fragment();
            if (fragment != null && fragment.startsWith("//")) {
                String className = fragment.substring(2);
                // Try context package first
                EClassifier classifier = contextPackage.getEClassifier(className);
                if (classifier instanceof EClass eClass) {
                    return eClass;
                }
                String nsUri = uri.trimFragment().toString();
                // Then the metadata registry this package was published through
                EClass fromRegistry = findInPackages(lookup, nsUri, className);
                if (fromRegistry != null) {
                    return fromRegistry;
                }
                // Last tier: the global registry, for foreign / plain-EMF packages
                EPackage pkg = EPackage.Registry.INSTANCE.getEPackage(nsUri);
                if (pkg != null) {
                    classifier = pkg.getEClassifier(className);
                    if (classifier instanceof EClass eClass) {
                        return eClass;
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warning("Failed to resolve EClass URI: " + uriStr + " — " + e.getMessage());
        }
        return null;
    }

    /**
     * Extends a caller's {@code eClassResolver} with this service's own registry-backed lookup
     * (issue #207).
     * <p>
     * A {@code fallbackEClass} is a URI in an annotation, resolved at read time through
     * whatever function the caller passes. The caller's resolver goes first — on a load it is
     * the per-load package resolver, which knows the version this load selected — but when it
     * comes up empty the metadata registry these mappings were built from still knows the
     * class. Leaving that lookup to the caller is what made a configured fallback fail in a
     * runtime whose global {@code EPackage.Registry} is empty.
     * </p>
     */
    private Function<String, EClass> withOwnLookup(Function<String, EClass> eClassResolver) {
        return uri -> {
            EClass fromCaller = eClassResolver != null ? eClassResolver.apply(uri) : null;
            if (fromCaller != null) {
                return fromCaller;
            }
            return resolveRegisteredEClass(uri);
        };
    }

    /**
     * Resolves a full class URI ({@code nsURI#//ClassName}) against the
     * registered packages.
     */
    private EClass resolveRegisteredEClass(String uriStr) {
        if (uriStr == null || uriStr.isEmpty()) {
            return null;
        }
        URI uri = URI.createURI(uriStr);
        String fragment = uri.fragment();
        if (fragment == null || !fragment.startsWith("//")) {
            return null;
        }
        return findInPackages(packageLookup, uri.trimFragment().toString(), fragment.substring(2));
    }

    /**
     * Looks a class up in the registered versions of an nsURI.
     * <p>
     * All of them are tried and the first that carries the class wins: unlike a read, a mapping
     * annotation is resolved once at registration time and has no load to take a pin from, so
     * there is no version to prefer. The per-load composed view (B.6) is what scopes the result
     * to a version, and it rejects a value that ends up mapped to two different classes.
     * </p>
     */
    private static EClass findInPackages(Function<String, List<PackageMetadata>> lookup, String nsUri,
            String className) {
        if (nsUri == null) {
            return null;
        }
        for (PackageMetadata candidate : lookup.apply(nsUri)) {
            EPackage ePackage = candidate.getEPackage();
            if (ePackage == null) {
                continue;
            }
            if (ePackage.getEClassifier(className) instanceof EClass eClass) {
                return eClass;
            }
        }
        return null;
    }

    /**
     * Registers discriminator mappings from a ClassMetadata.
     * <p>
     * Extracts the discriminator value and path from the {@link ClassCodecAspect} if present.
     * The discriminator path (e.g., "info.sensorType") is set at the registry level since
     * all classes in the same mapId share the same path.
     * </p>
     * <p>
     * If the concrete class doesn't have a discriminatorPath in its typeConfig, we look
     * at the supertype hierarchy to find it (typically defined on an abstract base class).
     * </p>
     *
     * @param classMetadata the class metadata to process
     */
    public void registerFromClassMetadata(ClassMetadata classMetadata) {
        Objects.requireNonNull(classMetadata, "classMetadata must not be null");
        registerFromClassMetadata(classMetadata, TypeDiscriminatorService::classAspect);
    }

    /** Iterates the live aspect list: only for metadata no other thread changes meanwhile. */
    private static ClassCodecAspect classAspect(ClassMetadata classMetadata) {
        return classMetadata.getAspects().stream()
                .map(entry -> entry.getContent())
                .filter(ClassCodecAspect.class::isInstance)
                .map(ClassCodecAspect.class::cast)
                .findFirst()
                .orElse(null);
    }

    private void registerFromClassMetadata(ClassMetadata classMetadata,
            Function<ClassMetadata, ClassCodecAspect> aspects) {
        EClass eClass = classMetadata.getEClass();
        if (eClass == null) {
            return;
        }

        // Extract discriminator from the ClassCodecAspect carried by an AspectEntry
        Optional.ofNullable(aspects.apply(classMetadata))
                .ifPresent(aspect -> {
                    String discriminator = aspect.getDiscriminatorValue();
                    if (discriminator != null && !discriminator.isEmpty()) {
                        // Determine mapId from typeMapping/{mapId} annotation source
                        String mapId = resolveMapId(aspect, eClass);
                        if (mapId == null) {
                            LOGGER.warning("Discriminator value '" + discriminator
                                    + "' on " + eClass.getName() + " but no typeMapping annotation found");
                            return;
                        }
                        TypeDiscriminatorRegistry registry = getOrCreateRegistry(mapId);
                        registry.register(discriminator, eClass);

                        // Set discriminator path if present (from typeConfig or inherited)
                        String discriminatorPath = resolveDiscriminatorPath(eClass, aspect, mapId);
                        if (discriminatorPath != null && !discriminatorPath.isEmpty()
                                && registry.getDiscriminatorPath() == null) {
                            registry.setDiscriminatorPath(discriminatorPath);
                        }
                    }
                });
    }

    /**
     * Resolves the discriminator path for an EClass.
     * <p>
     * First checks the class's own typeConfig. If not found, walks up the
     * supertype hierarchy scanning for {@code typeMapping/{mapId}} annotation sources
     * that contain a {@code typeDiscriminatorPath} detail.
     * </p>
     *
     * @param eClass the EClass to check
     * @param aspect the current class's aspect (may be null)
     * @param mapId the mapId context to search within
     * @return the discriminator path, or null if not found
     */
    private String resolveDiscriminatorPath(EClass eClass, ClassCodecAspect aspect, String mapId) {
        // First check the current class's typeConfig
        if (aspect != null && aspect.getTypeConfig() != null) {
            String path = aspect.getTypeConfig().getDiscriminatorPath();
            if (path != null && !path.isEmpty()) {
                return path;
            }
        }

        // Walk up the supertype hierarchy scanning for typeMapping/{mapId} sources
        String expectedSource = TYPE_MAPPING_SOURCE_PREFIX + mapId;
        for (EClass superType : eClass.getEAllSuperTypes()) {
            EAnnotation ann = superType.getEAnnotation(expectedSource);
            if (ann != null) {
                String path = ann.getDetails().get(KEY_TYPE_DISCRIMINATOR_PATH);
                if (path != null && !path.isEmpty()) {
                    return path;
                }
            }
        }

        return null;
    }

    /**
     * Resolves the mapId for a ClassCodecAspect by scanning for {@code typeMapping/{mapId}} annotation sources.
     * <p>
     * Scans the EClass's annotations for sources starting with {@code TYPE_MAPPING_SOURCE_PREFIX}.
     * The mapId is extracted from the source URI suffix.
     * </p>
     *
     * @param aspect the codec aspect
     * @param eClass the EClass to scan for annotations
     * @return the mapId to use, or null if no typeMapping annotation found
     */
    private String resolveMapId(ClassCodecAspect aspect, EClass eClass) {
        // First check the aspect's typeConfig (already parsed by CodecAspectProvider)
        if (aspect.getTypeConfig() != null && aspect.getTypeConfig().getMapId() != null
                && !aspect.getTypeConfig().getMapId().isEmpty()) {
            return aspect.getTypeConfig().getMapId();
        }
        // Scan annotations directly for typeMapping/{mapId} source
        for (EAnnotation ann : eClass.getEAnnotations()) {
            String source = ann.getSource();
            if (source != null && source.startsWith(TYPE_MAPPING_SOURCE_PREFIX)) {
                String mapId = source.substring(TYPE_MAPPING_SOURCE_PREFIX.length());
                if (!mapId.isEmpty()) {
                    return mapId;
                }
            }
        }
        return null;
    }

    /**
     * Registers static mappings from a {@code typeMapping/{mapId}} annotation on an EClass.
     * <p>
     * Static mappings are key/value details in the annotation where the key is a discriminator
     * value and the value is an EClass URI. Known keys ({@code typeDiscriminatorPath},
     * {@code typeDiscriminator}, {@code fallbackStrategy}, {@code fallbackEClass}) are excluded
     * from mapping registration — they are configuration keys, not mapping entries.
     * </p>
     *
     * @param mapId the mapId extracted from the annotation source
     * @param details the annotation details (key/value pairs)
     * @param eClassResolver function that resolves EClass URI strings to EClass instances
     */
    public void registerStaticMappings(String mapId, Map<String, String> details,
            Function<String, EClass> eClassResolver) {
        Objects.requireNonNull(mapId, "mapId must not be null");
        Objects.requireNonNull(details, "details must not be null");
        Objects.requireNonNull(eClassResolver, "eClassResolver must not be null");

        TypeDiscriminatorRegistry registry = getOrCreateRegistry(mapId);

        // Parse discriminator path
        String path = details.get(KEY_TYPE_DISCRIMINATOR_PATH);
        if (path != null && !path.isEmpty()) {
            registry.setDiscriminatorPath(path);
        }

        // Parse fallback configuration
        String fallbackStrategyStr = details.get(KEY_FALLBACK_STRATEGY);
        if (fallbackStrategyStr != null && !fallbackStrategyStr.isEmpty()) {
            try {
                registry.setFallbackStrategy(FallbackStrategy.valueOf(fallbackStrategyStr));
            } catch (IllegalArgumentException e) {
                LOGGER.warning("[" + mapId + "] Invalid fallbackStrategy: " + fallbackStrategyStr);
            }
        }

        String fallbackEClassUri = details.get(KEY_FALLBACK_ECLASS);
        if (fallbackEClassUri != null && !fallbackEClassUri.isEmpty()) {
            registry.setFallbackEClass(fallbackEClassUri);
        }

        // Register mapping entries (exclude known configuration keys)
        for (Map.Entry<String, String> entry : details.entrySet()) {
            String key = entry.getKey();
            if (isTypeMappingConfigKey(key)) {
                continue;
            }
            String eClassUri = entry.getValue();
            if (eClassUri == null || eClassUri.isEmpty()) {
                continue;
            }
            EClass eClass = eClassResolver.apply(eClassUri);
            if (eClass != null) {
                registry.register(key, eClass);
            } else {
                LOGGER.warning("[" + mapId + "] Could not resolve EClass URI: " + eClassUri
                        + " for discriminator '" + key + "'");
            }
        }
    }

    /**
     * Registers inline mappings from an {@code inlineMapping} annotation on an EReference.
     * <p>
     * The mapId for inline mappings is derived from the EReference URI
     * ({@code EcoreUtil.getURI(reference).toString()}), making each inline mapping
     * scoped to a specific reference.
     * </p>
     *
     * @param reference the EReference with the inlineMapping annotation
     * @param details the annotation details (key/value pairs)
     * @param eClassResolver function that resolves EClass URI strings to EClass instances
     * @return the mapId used for this inline mapping (the EReference URI)
     */
    public String registerInlineMappings(EReference reference, Map<String, String> details,
            Function<String, EClass> eClassResolver) {
        Objects.requireNonNull(reference, "reference must not be null");
        Objects.requireNonNull(details, "details must not be null");
        Objects.requireNonNull(eClassResolver, "eClassResolver must not be null");

        String mapId = EcoreUtil.getURI(reference).toString();
        TypeDiscriminatorRegistry registry = getOrCreateRegistry(mapId);

        // Parse fallback configuration
        String fallbackStrategyStr = details.get(KEY_FALLBACK_STRATEGY);
        if (fallbackStrategyStr != null && !fallbackStrategyStr.isEmpty()) {
            try {
                registry.setFallbackStrategy(FallbackStrategy.valueOf(fallbackStrategyStr));
            } catch (IllegalArgumentException e) {
                LOGGER.warning("[" + mapId + "] Invalid fallbackStrategy: " + fallbackStrategyStr);
            }
        }

        String fallbackEClassUri = details.get(KEY_FALLBACK_ECLASS);
        if (fallbackEClassUri != null && !fallbackEClassUri.isEmpty()) {
            registry.setFallbackEClass(fallbackEClassUri);
        }

        // Register mapping entries (exclude known configuration keys)
        for (Map.Entry<String, String> entry : details.entrySet()) {
            String key = entry.getKey();
            if (isInlineMappingConfigKey(key)) {
                continue;
            }
            String eClassUri = entry.getValue();
            if (eClassUri == null || eClassUri.isEmpty()) {
                continue;
            }
            EClass eClass = eClassResolver.apply(eClassUri);
            if (eClass != null) {
                registry.register(key, eClass);
            } else {
                LOGGER.warning("[" + mapId + "] Could not resolve EClass URI: " + eClassUri
                        + " for inline discriminator '" + key + "'");
            }
        }

        return mapId;
    }

    /**
     * Resolves an EClass for a discriminator value in a specific mapId context,
     * applying the registry's fallback strategy.
     *
     * @param mapId the namespace identifier
     * @param discriminatorValue the discriminator value to resolve
     * @param eClassResolver function that resolves EClass URI strings to EClass instances
     * @return the resolved EClass, or null if not found and strategy is SKIP
     * @throws IllegalStateException on ERROR strategy, or FALLBACK with no fallbackEClass
     */
    @Override
    public EClass resolve(String mapId, String discriminatorValue, Function<String, EClass> eClassResolver) {
        TypeDiscriminatorRegistry registry = getRegistry(mapId);
        if (registry == null) {
            return null;
        }
        return registry.resolve(discriminatorValue, withOwnLookup(eClassResolver));
    }

    /**
     * Resolves an EClass for an inline mapping on an EReference.
     * <p>
     * Uses the EReference URI as mapId to look up the inline mapping registry.
     * </p>
     *
     * @param reference the EReference with inline mapping
     * @param discriminatorValue the discriminator value to resolve
     * @param eClassResolver function that resolves EClass URI strings to EClass instances
     * @return the resolved EClass, or null if no inline mapping exists or value not found
     */
    @Override
    public EClass resolveForReference(EReference reference, String discriminatorValue,
            Function<String, EClass> eClassResolver) {
        if (reference == null) {
            return null;
        }
        String mapId = EcoreUtil.getURI(reference).toString();
        return resolve(mapId, discriminatorValue, eClassResolver);
    }

    /**
     * Checks if a key is a configuration key for typeMapping annotations (not a mapping entry).
     */
    private boolean isTypeMappingConfigKey(String key) {
        return KEY_TYPE_DISCRIMINATOR_PATH.equals(key)
                || KEY_TYPE_DISCRIMINATOR.equals(key)
                || KEY_FALLBACK_STRATEGY.equals(key)
                || KEY_FALLBACK_ECLASS.equals(key);
    }

    /**
     * Checks if a key is a configuration key for inlineMapping annotations (not a mapping entry).
     */
    private boolean isInlineMappingConfigKey(String key) {
        return KEY_FALLBACK_STRATEGY.equals(key)
                || KEY_FALLBACK_ECLASS.equals(key);
    }

    /**
     * Gets or creates a registry for the given mapId.
     *
     * @param mapId the namespace identifier
     * @return the registry for this mapId
     */
    public TypeDiscriminatorRegistry getOrCreateRegistry(String mapId) {
        Objects.requireNonNull(mapId, "mapId must not be null");
        return registries.computeIfAbsent(mapId, TypeDiscriminatorRegistry::new);
    }

    /**
     * Gets a registry for the given mapId, or null if not exists.
     *
     * @param mapId the namespace identifier
     * @return the registry, or null if not found
     */
    public TypeDiscriminatorRegistry getRegistry(String mapId) {
        if (mapId == null) {
            return null;
        }
        return registries.get(mapId);
    }

    /**
     * Checks if a registry exists for the given mapId.
     *
     * @param mapId the namespace identifier
     * @return true if a registry exists
     */
    public boolean hasRegistry(String mapId) {
        return mapId != null && registries.containsKey(mapId);
    }

    /**
     * Gets the EClass for a discriminator value in a specific mapId context.
     *
     * @param mapId the namespace identifier
     * @param discriminatorValue the discriminator value
     * @return the corresponding EClass, or null if not found
     */
    @Override
    public EClass getEClass(String mapId, String discriminatorValue) {
        TypeDiscriminatorRegistry registry = getRegistry(mapId);
        return registry != null ? registry.getEClass(discriminatorValue) : null;
    }

    /**
     * Gets the EClass for a discriminator value, searching all registries.
     * <p>
     * This method searches through all registries and returns the first match.
     * Use {@link #getEClass(String, String)} when the mapId is known.
     * </p>
     *
     * @param discriminatorValue the discriminator value
     * @return the corresponding EClass, or null if not found in any registry
     */
    @Override
    public EClass getEClassFromAny(String discriminatorValue) {
        if (discriminatorValue == null) {
            return null;
        }
        for (TypeDiscriminatorRegistry registry : registries.values()) {
            EClass eClass = registry.getEClass(discriminatorValue);
            if (eClass != null) {
                return eClass;
            }
        }
        return null;
    }

    /**
     * Resolves an EClass from a discriminator value, searching all registries.
     * <p>
     * This is the untargeted lookup, used when the expected class belongs to no registry.
     * Only a direct match counts: a fallback strategy (ERROR, FALLBACK) belongs to the
     * registry it is configured on and is applied only by the targeted
     * {@link #resolve(String, String, Function)}. Applying some registry's fallback here would
     * let an unrelated mapping fail or re-type a class it does not cover (issue #238); on no
     * match the caller continues with the type strategy (spec 08 §7.3).
     * </p>
     *
     * @param discriminatorValue the discriminator value to resolve
     * @param eClassResolver function that resolves EClass URI strings to EClass instances
     * @return the resolved EClass, or null if no registry maps the value
     */
    @Override
    public EClass resolveFromAny(String discriminatorValue, Function<String, EClass> eClassResolver) {
        if (discriminatorValue == null) {
            return null;
        }

        for (TypeDiscriminatorRegistry registry : registries.values()) {
            EClass eClass = registry.getEClass(discriminatorValue);
            if (eClass != null) {
                return eClass;
            }
        }
        return null;
    }

    /**
     * Gets the discriminator value for an EClass in a specific mapId context.
     *
     * @param mapId the namespace identifier
     * @param eClass the EClass
     * @return the corresponding discriminator value, or null if not found
     */
    @Override
    public String getDiscriminatorValue(String mapId, EClass eClass) {
        TypeDiscriminatorRegistry registry = getRegistry(mapId);
        return registry != null ? registry.getDiscriminatorValue(eClass) : null;
    }

    /**
     * Gets the discriminator value for an EClass, searching all registries.
     *
     * @param eClass the EClass
     * @return the corresponding discriminator value, or null if not found
     */
    @Override
    public String getDiscriminatorValueFromAny(EClass eClass) {
        if (eClass == null) {
            return null;
        }
        for (TypeDiscriminatorRegistry registry : registries.values()) {
            String discriminator = registry.getDiscriminatorValue(eClass);
            if (discriminator != null) {
                return discriminator;
            }
        }
        return null;
    }

    /**
     * Gets the discriminator value for an EClass in a reference-scoped inline mapping.
     * <p>
     * Uses the EReference URI as mapId to look up the inline mapping registry.
     * This is the serialization counterpart to {@link #resolveForReference}.
     * </p>
     *
     * @param reference the EReference with inline mapping
     * @param eClass the EClass to look up
     * @return the discriminator value, or null if no inline mapping exists or EClass not found
     */
    @Override
    public String getDiscriminatorValueForReference(EReference reference, EClass eClass) {
        if (reference == null || eClass == null) {
            return null;
        }
        String mapId = EcoreUtil.getURI(reference).toString();
        return getDiscriminatorValue(mapId, eClass);
    }

    /**
     * Gets the discriminator path for a specific mapId.
     *
     * @param mapId the namespace identifier
     * @return the discriminator path, or null if not set
     */
    @Override
    public String getDiscriminatorPath(String mapId) {
        TypeDiscriminatorRegistry registry = getRegistry(mapId);
        return registry != null ? registry.getDiscriminatorPath() : null;
    }

    /**
     * Gets the first available discriminator path from any registry.
     * <p>
     * This is useful when the mapId is unknown and you need to find
     * the discriminator path to scan the JSON content.
     * </p>
     *
     * @return the first non-null discriminator path, or null if none found
     */
    @Override
    public String getAnyDiscriminatorPath() {
        for (TypeDiscriminatorRegistry registry : registries.values()) {
            String path = registry.getDiscriminatorPath();
            if (path != null) {
                return path;
            }
        }
        return null;
    }

    /**
     * Finds a registry that has a discriminator path set.
     * <p>
     * Used for hint-free deserialization where we need to find which registry
     * can be used for type resolution.
     * </p>
     *
     * @return the first registry with a discriminator path, or null if none
     */
    public TypeDiscriminatorRegistry findRegistryWithPath() {
        for (TypeDiscriminatorRegistry registry : registries.values()) {
            if (registry.getDiscriminatorPath() != null) {
                return registry;
            }
        }
        return null;
    }

    /**
     * Gets the typeMapping mapId for an EClass by scanning its annotations.
     * <p>
     * Looks for annotations with source starting with {@code http://eclipse.org/fennec/codec/typeMapping/}
     * and extracts the mapId suffix. This allows callers to determine which registry
     * should be used for resolution without needing access to the internal aspect objects.
     * </p>
     *
     * @param eClass the EClass to scan
     * @return the mapId, or null if no typeMapping annotation found
     */
    @Override
    public String getMapIdForEClass(EClass eClass) {
        if (eClass == null) {
            return null;
        }
        // Check the EClass itself first
        String mapId = mapIdOf(eClass);
        if (mapId != null) {
            return mapId;
        }
        // Walk up the supertype hierarchy
        for (EClass superType : eClass.getEAllSuperTypes()) {
            mapId = mapIdOf(superType);
            if (mapId != null) {
                return mapId;
            }
        }
        return null;
    }

    /** The mapId of one class: a configured assignment first, then its annotations. */
    private String mapIdOf(EClass eClass) {
        String assigned = assignedMapIds.get(eClass);
        return assigned != null ? assigned : extractMapIdFromAnnotations(eClass);
    }

    // ========================================================================
    // Configuration overlay (issue #239)
    // ========================================================================

    /**
     * Assigns a class to a registry by configuration, as a {@code typeMapping/{mapId}}
     * annotation on it would. Subclasses inherit the assignment through
     * {@link #getMapIdForEClass(EClass)}, which is what the write side uses to find the
     * discriminator value of a concrete class.
     * <p>
     * Meant for the per-operation instance built for one load or save: option-supplied
     * mappings must not reach the shared, model-derived views (spec 08 §7.4).
     * </p>
     *
     * @param eClass the configured class
     * @param mapId the registry it belongs to
     */
    public void assignMapId(EClass eClass, String mapId) {
        Objects.requireNonNull(eClass, "eClass must not be null");
        Objects.requireNonNull(mapId, "mapId must not be null");
        assignedMapIds.put(eClass, mapId);
    }

    /**
     * Sets the registry-level settings a configuration supplies. A {@code null} argument
     * leaves the current setting, so an option only changes what it names.
     *
     * @param mapId the registry to configure, created when missing
     * @param discriminatorPath the discriminator path, or null to keep
     * @param fallbackStrategy the fallback strategy, or null to keep
     * @param fallbackEClass the fallback EClass URI, or null to keep
     */
    public void configureRegistry(String mapId, String discriminatorPath,
            FallbackStrategy fallbackStrategy, String fallbackEClass) {
        TypeDiscriminatorRegistry registry = getOrCreateRegistry(mapId);
        if (discriminatorPath != null) {
            registry.setDiscriminatorPath(discriminatorPath);
        }
        if (fallbackStrategy != null) {
            registry.setFallbackStrategy(fallbackStrategy);
        }
        if (fallbackEClass != null) {
            registry.setFallbackEClass(fallbackEClass);
        }
    }

    /**
     * Registers a mapping from configuration. It replaces a mapping of the same value from
     * the model, including the replaced class's reverse entry, since configuration ranks above
     * annotations.
     *
     * @param mapId the registry, created when missing
     * @param discriminatorValue the discriminator value
     * @param eClass the class the value stands for
     */
    public void registerOverride(String mapId, String discriminatorValue, EClass eClass) {
        TypeDiscriminatorRegistry registry = getOrCreateRegistry(mapId);
        EClass existing = registry.getEClass(discriminatorValue);
        if (existing != null && existing != eClass) {
            registry.unregister(discriminatorValue);
        }
        registry.register(discriminatorValue, eClass);
    }

    /**
     * Extracts the mapId from a {@code typeMapping/{mapId}} annotation on an EClass.
     *
     * @param eClass the EClass to check
     * @return the mapId, or null if no typeMapping annotation found
     */
    private String extractMapIdFromAnnotations(EClass eClass) {
        for (EAnnotation ann : eClass.getEAnnotations()) {
            String source = ann.getSource();
            if (source != null && source.startsWith(TYPE_MAPPING_SOURCE_PREFIX)) {
                String mapId = source.substring(TYPE_MAPPING_SOURCE_PREFIX.length());
                if (!mapId.isEmpty()) {
                    return mapId;
                }
            }
        }
        return null;
    }

    /**
     * Returns all registered mapIds.
     */
    public Set<String> getMapIds() {
        return Collections.unmodifiableSet(registries.keySet());
    }

    /**
     * Returns all registries.
     */
    public Collection<TypeDiscriminatorRegistry> getRegistries() {
        return Collections.unmodifiableCollection(registries.values());
    }

    /**
     * Returns the total number of mappings across all registries.
     */
    public int getTotalMappings() {
        return registries.values().stream()
                .mapToInt(TypeDiscriminatorRegistry::size)
                .sum();
    }

    /**
     * Unregisters all discriminator mappings for EClasses from a specific package.
     * <p>
     * This method removes all discriminators that were registered for EClasses
     * belonging to the specified EPackage. Used when an EPackage is dynamically
     * unregistered from the MetadataService.
     * </p>
     *
     * @param packageMetadata the package metadata to unregister
     */
    public void unregisterPackage(PackageMetadata packageMetadata) {
        if (packageMetadata == null) {
            return;
        }
        // The cached view holds the PackageMetadata, and with it the EPackage and every
        // EClass in it. Without this the map grows for the lifetime of the JVM in a dynamic
        // deployment, and a re-registered package is served the view of its predecessor
        // (issue #81)
        PER_PACKAGE_VIEW.remove(packageMetadata);
        String nsURI = packageMetadata.getNsURI();
        if (nsURI != null) {
            announcedPackages.computeIfPresent(nsURI, (key, known) -> without(known, packageMetadata));
        }
        for (ClassMetadata classMetadata : packageMetadata.getClasses()) {
            unregisterClass(classMetadata);
        }
    }

    /**
     * Unregisters discriminator mapping for a specific EClass.
     *
     * @param classMetadata the class metadata to unregister
     */
    public void unregisterClass(ClassMetadata classMetadata) {
        if (classMetadata == null) {
            return;
        }
        EClass eClass = classMetadata.getEClass();
        if (eClass == null) {
            return;
        }

        // Find and remove from all registries that have this EClass
        for (TypeDiscriminatorRegistry registry : registries.values()) {
            String discriminator = registry.getDiscriminatorValue(eClass);
            if (discriminator != null) {
                registry.unregister(discriminator);
                LOGGER.fine("Unregistered discriminator '" + discriminator + "' for " + eClass.getName());
            }
        }
    }

    /**
     * Clears all registries.
     */
    @Override
    public void clear() {
        registries.clear();
    }

    @Override
    public String toString() {
        return "TypeDiscriminatorService[registries=" + registries.size()
                + ", totalMappings=" + getTotalMappings() + "]";
    }
}
